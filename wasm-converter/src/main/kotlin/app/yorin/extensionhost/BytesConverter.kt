package app.yorin.extensionhost

import com.googlecode.d2j.Method
import com.googlecode.d2j.converter.IR2JConverter
import com.googlecode.d2j.dex.ClassVisitorFactory
import com.googlecode.d2j.dex.Dex2Asm.ClzCtx
import com.googlecode.d2j.dex.DexExceptionHandler
import com.googlecode.d2j.dex.ExDex2Asm
import com.googlecode.d2j.dex.LambadaNameSafeClassAdapter
import com.googlecode.d2j.node.DexClassNode
import com.googlecode.d2j.node.DexFileNode
import com.googlecode.d2j.node.DexMethodNode
import com.googlecode.d2j.reader.DexFileReader
import com.googlecode.d2j.reader.MultiDexFileReader
import com.googlecode.d2j.visitors.DexClassVisitor
import com.googlecode.d2j.visitors.DexFileVisitor
import com.googlecode.dex2jar.ir.IrMethod
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type

/**
 * Dex2JarConverter.convert for the WebAssembly converter (wasm-converter, TeaVM): single-threaded and in memory, with
 * the class hierarchy from a host table instead of a class loader.
 * Input: the .cs3/.apk bytes (zip) or a bare dex; [hostTable]: "name super iface,iface flag" lines for host + JDK classes.
 * Output: class name (internal, with .class) -> framed class bytes, sorted. Zipping is left to the caller.
 */
class BytesConverter(hostTable: String, private val cellBudget: Long = 48_000_000L) {
    private class TooLarge(name: String, cells: Long) : Exception("$name ($cells)")

    class Info(val superName: String?, val interfaces: List<String>, val isInterface: Boolean)

    private val host = HashMap<String, Info>()

    init {
        for (line in hostTable.split('\n')) {
            if (line.isEmpty()) continue
            val p = line.split(' ')
            host[p[0]] = Info(p[1].ifEmpty { null }.takeIf { it != "-" }, if (p[2] == "-") emptyList() else p[2].split(','), p[3] == "1")
        }
    }

    val errors = ArrayList<String>()
    val skipped = ArrayList<String>()
    val direct = ArrayList<String>()
    var log: (String) -> Unit = {}

    fun convert(input: ByteArray): java.util.TreeMap<String, ByteArray> {
        val fallback = arrayOfNulls<DexFallback>(1)
        val directKeys = HashSet<String>()
        val handler = object : DexExceptionHandler {
            override fun handleFileException(e: Exception) {
                errors += "file: $e"
            }

            override fun handleMethodTranslateException(method: Method, node: DexMethodNode, mv: MethodVisitor, e: Exception) {
                var failedWhy = ""
                if (e !is TooLarge) {
                    errors += "${method.owner}.${method.name}: $e"
                    return
                }
                try {
                    fallback[0]!!.translate(node, mv)
                    direct += e.message.orEmpty()
                    directKeys += "${method.owner.removePrefix("L").removeSuffix(";")}.${method.name}${method.desc}"
                    return
                } catch (u: Exception) {
                    failedWhy = u.message ?: u.toString()
                }
                mv.visitTypeInsn(Opcodes.NEW, "java/lang/UnsupportedOperationException")
                mv.visitInsn(Opcodes.DUP)
                mv.visitLdcInsn("${method.name} is too large to convert on this device")
                mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/UnsupportedOperationException", "<init>", "(Ljava/lang/String;)V", false)
                mv.visitInsn(Opcodes.ATHROW)
                mv.visitMaxs(3, 16)
                skipped += e.message.orEmpty() + " - " + failedWhy
            }
        }
        val t0 = System.currentTimeMillis()
        val raw = java.util.TreeMap<String, ByteArray>()
        val constructors = translate(input, handler, raw, fallback)
        val t1 = System.currentTimeMillis()
        log("dex2jar: ${raw.size} classes in ${t1 - t0} ms")
        if (errors.isNotEmpty()) throw IllegalStateException("dex2jar could not convert: ${errors.take(3).joinToString("; ")}")
        val out = java.util.TreeMap<String, ByteArray>()
        val hierarchy = Hierarchy(raw, host)
        for ((name, bytes) in raw) out[name] = withFrames(bytes, hierarchy, constructors, directKeys)
        log("frames: ${out.size} classes in ${System.currentTimeMillis() - t1} ms")
        return out
    }

    private fun translate(dex: ByteArray, handler: DexExceptionHandler, out: MutableMap<String, ByteArray>, fallback: Array<DexFallback?>): Map<String, Set<String>> {
        val reader = MultiDexFileReader.open(dex)
        val outline = DexFileNode()
        try {
            reader.accept(
                outline,
                DexFileReader.DONT_SANITIZE_NAMES or DexFileReader.IGNORE_READ_EXCEPTION or
                    DexFileReader.SKIP_CODE or DexFileReader.SKIP_DEBUG or DexFileReader.SKIP_FIELD_CONSTANT,
            )
        } catch (e: Exception) {
            handler.handleFileException(e)
        }
        val foreign = Dex2JarConverter.ForeignConstructors(outline)
        fallback[0] = DexFallback(foreign)
        val budget = cellBudget
        val factory = ClassVisitorFactory { _ ->
            val writer = ClassWriter(ClassWriter.COMPUTE_MAXS).apply { setComputeLimits(Dex2JarConverter.LIMIT_BYTES, Dex2JarConverter.LIMIT_OPERATIONS) }
            val names = LambadaNameSafeClassAdapter(writer, true)
            object : org.objectweb.asm.ClassVisitor(Opcodes.ASM9, names) {
                override fun visitEnd() {
                    super.visitEnd()
                    out[names.className + ".class"] = writer.toByteArray()
                }
            }
        }
        val dex2asm = object : ExDex2Asm(handler) {
            fun classInfo() = collectClzInfo(outline)

            override fun optimize(irMethod: IrMethod) {
                foreign.retarget(irMethod)
                T_CLEAN_LABEL.transform(irMethod)
                T_DEAD_CODE.transform(irMethod)
                T_REMOVE_LOCAL.transform(irMethod)
                T_REMOVE_CONST.transform(irMethod)
                T_ZERO.transform(irMethod)
                if (T_NPE.transformReportChanged(irMethod)) {
                    T_DEAD_CODE.transform(irMethod)
                    T_REMOVE_LOCAL.transform(irMethod)
                    T_REMOVE_CONST.transform(irMethod)
                }
                T_NEW.transform(irMethod)
                T_FILL_ARRAY.transform(irMethod)
                T_AGG.transform(irMethod)
                T_MULTI_ARRAY.transform(irMethod)
                T_VOID_INVOKE.transform(irMethod)
                T_DEAD_CODE.transform(irMethod)
                T_REMOVE_LOCAL.transform(irMethod)
                T_REMOVE_CONST.transform(irMethod)
                T_TYPE.transform(irMethod)
                val cells = irMethod.stmts.size.toLong() * irMethod.locals.size
                if (cells > budget) throw TooLarge("${irMethod.owner}.${irMethod.name}", cells)
                T_UNSSA.transform(irMethod)
                T_TRIM_EX.transform(irMethod)
                T_IR_2_J_REG_ASSIGN.transform(irMethod)
            }

            override fun ir2j(irMethod: IrMethod, mv: MethodVisitor, clzCtx: ClzCtx) {
                IR2JConverter().optimizeSynchronized(true).clzCtx(clzCtx).ir(irMethod).asm(mv).convert()
            }
        }
        val info = dex2asm.classInfo()
        var version = 0
        try {
            reader.accept(
                object : DexFileVisitor() {
                    override fun visitDexFileVersion(version0: Int) {
                        version = version0
                    }

                    override fun visit(access: Int, className: String, superClass: String?, interfaceNames: Array<String>?): DexClassVisitor {
                        return object : DexClassNode(access, className, superClass, interfaceNames) {
                            override fun visitEnd() {
                                super.visitEnd()
                                try {
                                    dex2asm.convertClass(version, this, factory, info)
                                } catch (e: Exception) {
                                    handler.handleFileException(e)
                                }
                            }
                        }
                    }
                },
                DexFileReader.DONT_SANITIZE_NAMES or DexFileReader.IGNORE_READ_EXCEPTION,
            )
        } catch (e: Exception) {
            handler.handleFileException(e)
        }
        return foreign.added
    }

    private fun withFrames(bytes: ByteArray, hierarchy: Hierarchy, constructors: Map<String, Set<String>>, ownLocals: Set<String>): ByteArray {
        val reader = ClassReader(WideLocals.wideLocalsApart(bytes, ownLocals))
        val writer = object : ClassWriter(COMPUTE_FRAMES) {
            override fun getCommonSuperClass(type1: String, type2: String) = hierarchy.commonSuperClass(type1, type2)
        }
        writer.setComputeLimits(Dex2JarConverter.LIMIT_BYTES, Dex2JarConverter.LIMIT_OPERATIONS)
        val fixer = object : org.objectweb.asm.ClassVisitor(Opcodes.ASM9, writer) {
            override fun visitMethod(access: Int, name: String?, descriptor: String?, signature: String?, exceptions: Array<out String>?): MethodVisitor {
                val mv = super.visitMethod(access, name, descriptor, signature, exceptions)
                return object : MethodVisitor(Opcodes.ASM9, mv) {
                    override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
                        val itf = isInterface || (opcode != Opcodes.INVOKEVIRTUAL && hierarchy.isInterface(owner))
                        super.visitMethodInsn(opcode, owner, name, descriptor, itf)
                    }
                }
            }

            override fun visitEnd() {
                for (desc in constructors[reader.className].orEmpty().sorted()) {
                    val mv = super.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_SYNTHETIC, "<init>", desc, null, null)
                    mv.visitCode()
                    mv.visitVarInsn(Opcodes.ALOAD, 0)
                    var slot = 1
                    for (arg in Type.getArgumentTypes(desc)) {
                        mv.visitVarInsn(arg.getOpcode(Opcodes.ILOAD), slot)
                        slot += arg.size
                    }
                    mv.visitMethodInsn(Opcodes.INVOKESPECIAL, reader.superName, "<init>", desc, false)
                    mv.visitInsn(Opcodes.RETURN)
                    mv.visitMaxs(0, 0)
                    mv.visitEnd()
                }
                super.visitEnd()
            }
        }
        reader.accept(fixer, ClassReader.SKIP_FRAMES)
        return writer.toByteArray()
    }

    private class Hierarchy(private val own: Map<String, ByteArray>, private val host: Map<String, Info>) {
        private val cache = HashMap<String, Info?>()

        private fun info(name: String): Info? {
            if (cache.containsKey(name)) return cache[name]
            val bytes = own["$name.class"]
            val value = if (bytes != null) {
                val reader = ClassReader(bytes)
                Info(reader.superName, reader.interfaces.toList(), reader.access and Opcodes.ACC_INTERFACE != 0)
            } else {
                host[name]
            }
            cache[name] = value
            return value
        }

        private fun supertypes(name: String): Set<String> {
            val out = LinkedHashSet<String>()
            val queue = ArrayDeque(listOf(name))
            while (queue.isNotEmpty()) {
                val n = queue.removeFirst()
                if (!out.add(n)) continue
                val i = info(n) ?: continue
                i.superName?.let(queue::add)
                queue.addAll(i.interfaces)
            }
            return out
        }

        fun isInterface(name: String): Boolean = !name.startsWith("[") && info(name)?.isInterface == true

        fun commonSuperClass(type1: String, type2: String): String {
            if (type2 in supertypes(type1)) return type2
            if (type1 in supertypes(type2)) return type1
            if (info(type1)?.isInterface != false || info(type2)?.isInterface != false) return "java/lang/Object"
            var t: String? = type1
            val of2 = supertypes(type2)
            while (t != null) {
                if (t in of2) return t
                t = info(t)?.superName
            }
            return "java/lang/Object"
        }
    }
}
