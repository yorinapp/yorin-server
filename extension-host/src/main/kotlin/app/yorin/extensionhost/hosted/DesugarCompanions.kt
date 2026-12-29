package app.yorin.extensionhost.hosted

import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * The parent class loader of user-added Kotatsu and IReader files: the host's classes plus the companion classes
 * Android's D8 writes for interfaces when it builds for Android before 7.0 (`Interface$-CC`).
 *
 * D8 moves an interface's default and static methods into `Interface$-CC` (`$default$name(self, …)` and `name(…)`),
 * and code that inherits or calls them calls the companion instead. An app that built the host's API with D8 has
 * these classes; a file dexed against the API (parsers only) and converted back to JVM classes looks for them in the
 * host. The JVM host has the plain interfaces, so this loader writes each companion when it is first asked for: its
 * methods run the interface's own default body (non-virtually) or its static method. Classes it doesn't know go to
 * [parent] as usual.
 */
class DesugarCompanions(parent: ClassLoader) : ClassLoader(parent) {

    override fun findClass(name: String): Class<*> {
        if (!name.endsWith(SUFFIX)) throw ClassNotFoundException(name)
        val owner = try {
            parent.loadClass(name.removeSuffix(SUFFIX))
        } catch (_: ClassNotFoundException) {
            throw ClassNotFoundException(name)
        }
        if (!owner.isInterface || !Modifier.isPublic(owner.modifiers)) throw ClassNotFoundException(name)
        val bytes = companion(name.replace('.', '/'), owner)
        return defineClass(name, bytes, 0, bytes.size)
    }

    private fun companion(internalName: String, owner: Class<*>): ByteArray {
        val ownerType = Type.getType(owner)
        val cw = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL or Opcodes.ACC_SYNTHETIC, internalName, null, "java/lang/Object", null)
        for (method in owner.declaredMethods) {
            if (!Modifier.isPublic(method.modifiers) || method.isSynthetic) continue
            val type = Type.getType(method)
            when {
                method.isDefault -> {
                    val descriptor = Type.getMethodDescriptor(type.returnType, ownerType, *type.argumentTypes)
                    val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "\$default\$${method.name}", descriptor, null, null)
                    defaultBody(mv, ownerType, method, type)
                }
                Modifier.isStatic(method.modifiers) -> {
                    val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, method.name, type.descriptor, null, null)
                    mv.visitCode()
                    var slot = 0
                    for (arg in type.argumentTypes) {
                        mv.visitVarInsn(arg.getOpcode(Opcodes.ILOAD), slot)
                        slot += arg.size
                    }
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, ownerType.internalName, method.name, type.descriptor, true)
                    mv.visitInsn(type.returnType.getOpcode(Opcodes.IRETURN))
                    mv.visitMaxs(0, 0)
                    mv.visitEnd()
                }
            }
        }
        cw.visitEnd()
        return cw.toByteArray()
    }

    /** `return (R) DesugarCompanions.callDefault(Owner.class, name, descriptor, new Object[] {self, args…})`. */
    private fun defaultBody(mv: MethodVisitor, ownerType: Type, method: Method, type: Type) {
        mv.visitCode()
        mv.visitLdcInsn(ownerType)
        mv.visitLdcInsn(method.name)
        mv.visitLdcInsn(type.descriptor)
        val args = type.argumentTypes
        pushInt(mv, args.size + 1)
        mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object")
        mv.visitInsn(Opcodes.DUP)
        pushInt(mv, 0)
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitInsn(Opcodes.AASTORE)
        var slot = 1
        args.forEachIndexed { i, arg ->
            mv.visitInsn(Opcodes.DUP)
            pushInt(mv, i + 1)
            mv.visitVarInsn(arg.getOpcode(Opcodes.ILOAD), slot)
            box(mv, arg)
            mv.visitInsn(Opcodes.AASTORE)
            slot += arg.size
        }
        mv.visitMethodInsn(
            Opcodes.INVOKESTATIC, HELPER, "callDefault",
            "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;", false,
        )
        unboxAndReturn(mv, type.returnType)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    private fun pushInt(mv: MethodVisitor, value: Int) {
        if (value <= 5) mv.visitInsn(Opcodes.ICONST_0 + value) else mv.visitIntInsn(Opcodes.BIPUSH, value)
    }

    private fun box(mv: MethodVisitor, type: Type) {
        val boxed = BOXES[type.sort] ?: return
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, boxed, "valueOf", "(${type.descriptor})L$boxed;", false)
    }

    private fun unboxAndReturn(mv: MethodVisitor, type: Type) {
        when (type.sort) {
            Type.VOID -> {
                mv.visitInsn(Opcodes.POP)
                mv.visitInsn(Opcodes.RETURN)
            }
            Type.OBJECT, Type.ARRAY -> {
                mv.visitTypeInsn(Opcodes.CHECKCAST, type.internalName)
                mv.visitInsn(Opcodes.ARETURN)
            }
            else -> {
                val boxed = BOXES.getValue(type.sort)
                mv.visitTypeInsn(Opcodes.CHECKCAST, boxed)
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, boxed, "${type.className}Value", "()${type.descriptor}", false)
                mv.visitInsn(type.getOpcode(Opcodes.IRETURN))
            }
        }
    }

    companion object {
        private const val SUFFIX = "\$-CC"
        private val HELPER = Type.getInternalName(DesugarCompanions::class.java)
        private val BOXES = mapOf(
            Type.BOOLEAN to "java/lang/Boolean", Type.BYTE to "java/lang/Byte", Type.CHAR to "java/lang/Character",
            Type.SHORT to "java/lang/Short", Type.INT to "java/lang/Integer", Type.LONG to "java/lang/Long",
            Type.FLOAT to "java/lang/Float", Type.DOUBLE to "java/lang/Double",
        )
        private val handles = ConcurrentHashMap<Triple<Class<*>, String, String>, MethodHandle>()

        /** Runs [owner]'s default method [name] on `args[0]` (the receiver), not an override of it. */
        @JvmStatic
        fun callDefault(owner: Class<*>, name: String, descriptor: String, args: Array<Any?>): Any? {
            val handle = handles.getOrPut(Triple(owner, name, descriptor)) {
                val type = MethodType.fromMethodDescriptorString(descriptor, owner.classLoader)
                MethodHandles.privateLookupIn(owner, MethodHandles.lookup()).findSpecial(owner, name, type, owner)
            }
            return handle.invokeWithArguments(*args)
        }
    }
}
