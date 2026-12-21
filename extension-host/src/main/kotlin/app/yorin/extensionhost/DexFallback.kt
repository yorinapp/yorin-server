package app.yorin.extensionhost

import com.googlecode.d2j.DexLabel
import com.googlecode.d2j.DexType
import com.googlecode.d2j.node.DexMethodNode
import com.googlecode.d2j.node.insn.ConstStmtNode
import com.googlecode.d2j.node.insn.DexLabelStmtNode
import com.googlecode.d2j.node.insn.DexStmtNode
import com.googlecode.d2j.node.insn.FieldStmtNode
import com.googlecode.d2j.node.insn.FillArrayDataStmtNode
import com.googlecode.d2j.node.insn.FilledNewArrayStmtNode
import com.googlecode.d2j.node.insn.JumpStmtNode
import com.googlecode.d2j.node.insn.MethodStmtNode
import com.googlecode.d2j.node.insn.PackedSwitchStmtNode
import com.googlecode.d2j.node.insn.SparseSwitchStmtNode
import com.googlecode.d2j.node.insn.Stmt1RNode
import com.googlecode.d2j.node.insn.Stmt2R1NNode
import com.googlecode.d2j.node.insn.Stmt2RNode
import com.googlecode.d2j.node.insn.Stmt3RNode
import com.googlecode.d2j.node.insn.TypeStmtNode
import com.googlecode.d2j.reader.Op
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodTooLargeException
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.LookupSwitchInsnNode
import org.objectweb.asm.tree.TableSwitchInsnNode
import org.objectweb.asm.tree.VarInsnNode
import org.objectweb.asm.tree.MethodNode
import java.util.IdentityHashMap

/**
 * Translates one dex method straight to JVM bytecode, register by register, for methods too large for dex2jar's SSA
 * pipeline (whose analysis keeps a frame of every local for every statement: an 18,000-statement method with 29,000
 * locals needs 1.7 GB). Here memory is linear: the dex statements, one small state (a category and a type id per dex
 * register) per label, and the emitted instructions.
 *
 * Each dex register has up to three JVM locals, one per kind: an int (also float bits), a reference, and a long (also
 * double bits). A kind's local only ever holds that kind, so the JVM never sees a register change type; which one an
 * instruction reads follows from the instruction (a call's parameter types, a field's type, `add-int` ...). Only
 * what the instruction does not say needs a type inferred per register ([Cat]): `move` and `if-eqz` (int or
 * reference), `const 0` (an int or null, so both locals are written) and untyped `aget` (int or float array).
 * Every local is set at method entry, so exception handlers see assigned locals whatever the try range covered.
 * ASM then computes the stack map frames, as for dex2jar's output.
 */
internal class DexFallback(private val foreign: Dex2JarConverter.ForeignConstructors) {

    class Unsupported(message: String) : Exception(message)

    /** Writes the translated body of [node] to [mv], or throws [Unsupported] (then the caller stubs the method). */
    fun translate(node: DexMethodNode, mv: MethodVisitor) = Run(foreign, node).translate(mv)

    private class State(n: Int) {
        val cat = ByteArray(n)
        val dsc = IntArray(n)

        fun copy(): State = State(cat.size).also {
            System.arraycopy(cat, 0, it.cat, 0, cat.size)
            System.arraycopy(dsc, 0, it.dsc, 0, dsc.size)
        }

        fun set(r: Int, c: Int, d: Int = 0) {
            // Writing half of a pair breaks the pair.
            if (cat[r].toInt() == WIDE && r + 1 < cat.size) cat[r + 1] = UNSET.toByte()
            if (cat[r].toInt() == HIGH && r > 0) cat[r - 1] = UNSET.toByte()
            cat[r] = c.toByte()
            dsc[r] = d
        }

        fun setWide(r: Int) {
            set(r, WIDE)
            if (r + 1 < cat.size) {
                if (cat[r + 1].toInt() == WIDE && r + 2 < cat.size) cat[r + 2] = UNSET.toByte()
                cat[r + 1] = HIGH.toByte()
                dsc[r + 1] = 0
            }
        }

        /** Merges [other] in; true when this changed. */
        fun mergeFrom(other: State): Boolean {
            var changed = false
            for (r in cat.indices) {
                val a = cat[r].toInt()
                val b = other.cat[r].toInt()
                var c = a
                var d = dsc[r]
                if (a != b) {
                    c = when {
                        a == ZERO && (b == INT || b == REF) -> b
                        b == ZERO && (a == INT || a == REF) -> a
                        else -> UNSET
                    }
                    if (c == REF) d = if (a == REF) dsc[r] else other.dsc[r]
                    if (c != REF) d = 0
                } else if (a == REF && dsc[r] != other.dsc[r]) {
                    d = 0
                }
                if (c != a || d != dsc[r]) {
                    cat[r] = c.toByte()
                    dsc[r] = d
                    changed = true
                }
            }
            return changed
        }
    }

    private class Run(val foreign: Dex2JarConverter.ForeignConstructors, val node: DexMethodNode) {
        val code = node.codeNode ?: throw Unsupported("no code")
        val stmts: Array<DexStmtNode> = code.stmts.toTypedArray()
        val n = stmts.size
        val method = node.method
        val isStatic = node.access and ACC_STATIC != 0
        val nRegs = code.totalRegister
        val paramTypes: Array<String> = method.parameterTypes
        val returnType: String = method.returnType
        val insSize = (if (isStatic) 0 else 1) + paramTypes.sumOf { if (it == "J" || it == "D") 2 else 1 }
        val firstParam = nRegs - insSize
        val argSlots = insSize

        // Type descriptors of references, by id; 0 is "unknown". Ids of uninitialised objects hold "N" + the type.
        val descs = ArrayList<String>().also { it += "" }
        val descIds = HashMap<String, Int>()

        fun id(desc: String): Int = descIds.getOrPut(desc) { descs.add(desc); descs.size - 1 }

        val labelIndex = IdentityHashMap<DexLabel, Int>()
        val asmLabels = IdentityHashMap<DexLabel, Label>()
        var handlersAt: Array<IntArray?> = arrayOfNulls(0)
        val entry = arrayOfNulls<State>(n)
        val consumed = BooleanArray(n)

        // Locals by kind and register.
        val slots = Array(3) { IntArray(nRegs + 1) { -1 } }
        var nextSlot = argSlots

        var out: MethodNode? = null
        var emitted = 0
        val labelPos = IdentityHashMap<DexLabel, Int>()
        val work = ArrayDeque<Int>()

        fun label(l: DexLabel): Label = asmLabels.getOrPut(l) { Label() }

        fun slot(kind: Int, r: Int): Int {
            var s = slots[kind][r]
            if (s < 0) {
                s = nextSlot
                nextSlot += if (kind == WIDE_KIND) 2 else 1
                slots[kind][r] = s
            }
            return s
        }

        fun translate(mv: MethodVisitor) {
            for (i in 0 until n) {
                val s = stmts[i]
                if (s is DexLabelStmtNode) labelIndex[s.label] = i
            }
            computeHandlers()
            dataflow()
            val body = MethodNode(ASM9, 0, "m", "()V", null, null)
            out = body
            emit()
            val pro = MethodNode(ASM9, 0, "m", "()V", null, null)
            finish(body, pro)
            val sz = org.objectweb.asm.commons.CodeSizeEvaluator(null); pro.instructions.accept(sz); body.instructions.accept(sz)
            // The size the JVM will see, as ASM counts it when the class is written.
            try {
                val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
                cw.setComputeLimits(Dex2JarConverter.LIMIT_BYTES, Dex2JarConverter.LIMIT_OPERATIONS)
                cw.visit(V1_8, ACC_PUBLIC, "T", null, "java/lang/Object", null)
                val probe = cw.visitMethod(ACC_PUBLIC or ACC_STATIC, "m", "()V", null, null)
                probe.visitCode()
                replay(body, pro, probe)
                cw.visitEnd()
                cw.toByteArray()
            } catch (e: MethodTooLargeException) {
                throw Unsupported("method is ${e.codeSize} bytes of code, over the JVM's limit")
            } catch (e: IllegalArgumentException) {
                throw Unsupported("method is over the JVM's code size limit once its jumps are widened")
            }
            replay(body, pro, mv)
        }

        fun replay(body: MethodNode, pro: MethodNode, mv: MethodVisitor) {
            body.instructions.resetLabels()
            pro.instructions.resetLabels()
            for (t in body.tryCatchBlocks) t.accept(mv)
            pro.instructions.accept(mv)
            body.instructions.accept(mv)
            mv.visitMaxs(0, 0)
        }

        /**
         * Gives the body's locals their final numbers, the most used first (locals 0 to 3 and up to 255 have shorter
         * instructions) and writes the prologue: the JVM's argument locals are copied aside, every local is zeroed,
         * then the arguments go into their registers' locals.
         */
        fun finish(body: MethodNode, pro: MethodNode) {
            // Arguments' locals, whatever the body used of them.
            class Param(val jvm: Int, val load: Int, val kind: Int, val reg: Int, val convert: String?, val size: Int)
            val params = ArrayList<Param>()
            var jvm = 0
            var reg = firstParam
            if (!isStatic) { params += Param(0, ALOAD, REF_KIND, reg, null, 1); jvm = 1; reg = firstParam + 1 }
            for (t in paramTypes) {
                params += when (t[0]) {
                    'J' -> Param(jvm, LLOAD, WIDE_KIND, reg, null, 2)
                    'D' -> Param(jvm, DLOAD, WIDE_KIND, reg, "doubleToRawLongBits", 2)
                    'F' -> Param(jvm, FLOAD, INT_KIND, reg, "floatToRawIntBits", 1)
                    'L', '[' -> Param(jvm, ALOAD, REF_KIND, reg, null, 1)
                    else -> Param(jvm, ILOAD, INT_KIND, reg, null, 1)
                }
                val size = params.last().size
                jvm += size
                reg += size
            }
            for (p in params) slot(p.kind, p.reg)
            val mustInit = eliminateDeadStores(body)

            val uses = IntArray(nextSlot)
            val widths = IntArray(nextSlot) { 1 }
            for (k in 0..2) for (r in 0..nRegs) {
                val id = slots[k][r]
                if (id >= 0 && k == WIDE_KIND) widths[id] = 2
            }
            var insn = body.instructions.first
            while (insn != null) {
                if (insn is VarInsnNode) uses[insn.`var`]++
                insn = insn.next
            }
            val order = (argSlots until nextSlot).sortedWith(compareBy({ -uses[it] }, { it }))
            val number = IntArray(nextSlot)
            var next = 0
            for (id in order) {
                number[id] = next
                next += widths[id]
            }
            insn = body.instructions.first
            while (insn != null) {
                if (insn is VarInsnNode) insn.`var` = number[insn.`var`]
                insn = insn.next
            }
            // A value stored and loaded again at once (a call's result used by the next call) is kept on the stack.
            insn = body.instructions.first
            while (insn != null) {
                val following = insn.next
                if (insn is VarInsnNode && following is VarInsnNode && following.`var` == insn.`var` &&
                    ((insn.opcode == ISTORE && following.opcode == ILOAD) || (insn.opcode == ASTORE && following.opcode == ALOAD) ||
                        (insn.opcode == LSTORE && following.opcode == LLOAD))
                ) {
                    body.instructions.insertBefore(insn, InsnNode(if (insn.opcode == LSTORE) DUP2 else DUP))
                    body.instructions.remove(following)
                    insn = insn.next
                    continue
                }
                insn = insn.next
            }
            val temps = next
            // Aside: the JVM's argument locals as they are.
            for (p in params) {
                pro.visitVarInsn(p.load, p.jvm)
                pro.visitVarInsn(storeFor(p.load), temps + p.jvm)
            }
            val paramIds = params.map { slots[it.kind][it.reg] }.toSet()
            for (k in 0..2) for (r in 0..nRegs) {
                val id = slots[k][r]
                // Only a local some path reads before writing needs a value first; arguments get theirs below.
                if (id < 0 || !mustInit.get(id) || id in paramIds) continue
                when (k) {
                    INT_KIND -> { pro.visitInsn(ICONST_0); pro.visitVarInsn(ISTORE, number[id]) }
                    REF_KIND -> { pro.visitInsn(ACONST_NULL); pro.visitVarInsn(ASTORE, number[id]) }
                    else -> { pro.visitInsn(LCONST_0); pro.visitVarInsn(LSTORE, number[id]) }
                }
            }
            for (p in params) {
                pro.visitVarInsn(p.load, temps + p.jvm)
                p.convert?.let {
                    pro.visitMethodInsn(INVOKESTATIC, if (p.kind == WIDE_KIND) "java/lang/Double" else "java/lang/Float", it, if (p.kind == WIDE_KIND) "(D)J" else "(F)I", false)
                }
                pro.visitVarInsn(storeOp(p.kind), number[slots[p.kind][p.reg]])
            }
        }

        private fun isStore(x: AbstractInsnNode) = x.opcode == ISTORE || x.opcode == ASTORE || x.opcode == LSTORE
        private fun isLoad(x: AbstractInsnNode) = x.opcode == ILOAD || x.opcode == ALOAD || x.opcode == LLOAD

        private fun isPush(x: AbstractInsnNode) = when (x.opcode) {
            ILOAD, ALOAD, LLOAD, ACONST_NULL, LCONST_0, LCONST_1, BIPUSH, SIPUSH, LDC -> true
            in ICONST_M1..ICONST_5 -> true
            else -> false
        }

        /**
         * Removes stores nothing reads afterwards (a `const 0` writes an int and a reference, one is dead; a register
         * copied for a use that never comes ...), by liveness of the locals over the body, handlers included. Answers
         * the locals some path reads before writing them: those need a first value at method entry.
         */
        fun eliminateDeadStores(body: MethodNode): java.util.BitSet {
            var mustInit = java.util.BitSet()
            repeat(4) {
                val result = removeDeadStores(body)
                mustInit = result.first
                if (!result.second) return mustInit
            }
            return mustInit
        }

        /** One round of dead-store removal; the locals to initialise, and whether anything was removed. */
        private fun removeDeadStores(body: MethodNode): Pair<java.util.BitSet, Boolean> {
            val insns = body.instructions.toArray()
            val count = insns.size
            val blockOf = IntArray(count)
            val starts = ArrayList<Int>()
            var fresh = true
            for (i in 0 until count) {
                val x = insns[i]
                if (x is LabelNode) fresh = true
                if (fresh) { starts += i; fresh = false }
                blockOf[i] = starts.size - 1
                if (x is JumpInsnNode || x is TableSwitchInsnNode || x is LookupSwitchInsnNode || x.opcode == ATHROW || x.opcode in IRETURN..RETURN) fresh = true
            }
            val blocks = starts.size
            fun end(b: Int) = if (b + 1 < blocks) starts[b + 1] else count
            val labelBlock = IdentityHashMap<LabelNode, Int>()
            for (i in 0 until count) (insns[i] as? LabelNode)?.let { labelBlock[it] = blockOf[i] }

            val use = Array(blocks) { java.util.BitSet() }
            val def = Array(blocks) { java.util.BitSet() }
            val succ = Array(blocks) { IntArray(0) }
            for (b in 0 until blocks) {
                for (i in starts[b] until end(b)) {
                    val x = insns[i]
                    if (isLoad(x)) { val v = (x as VarInsnNode).`var`; if (!def[b].get(v)) use[b].set(v) }
                    if (isStore(x)) def[b].set((x as VarInsnNode).`var`)
                }
                var last: AbstractInsnNode? = null
                for (i in end(b) - 1 downTo starts[b]) { last = insns[i]; if (last !is LabelNode) break }
                val next = if (b + 1 < blocks) intArrayOf(b + 1) else IntArray(0)
                succ[b] = when {
                    last is JumpInsnNode -> if (last.opcode == GOTO) intArrayOf(labelBlock[last.label]!!) else next + labelBlock[last.label]!!
                    last is TableSwitchInsnNode -> (last.labels + last.dflt).map { labelBlock[it]!! }.toIntArray()
                    last is LookupSwitchInsnNode -> (last.labels + last.dflt).map { labelBlock[it]!! }.toIntArray()
                    last != null && (last.opcode == ATHROW || last.opcode in IRETURN..RETURN) -> IntArray(0)
                    else -> next
                }
            }
            // Handlers covering each block: those of the try ranges that contain it.
            val handlers = Array(blocks) { ArrayList<Int>() }
            for (t in body.tryCatchBlocks) {
                val from = labelBlock[t.start] ?: continue
                val to = labelBlock[t.end] ?: blocks
                val h = labelBlock[t.handler] ?: continue
                for (b in from until to) handlers[b] += h
            }

            val liveIn = Array(blocks) { java.util.BitSet() }
            val liveOut = Array(blocks) { java.util.BitSet() }
            val extra = Array(blocks) { java.util.BitSet() }
            var changed = true
            while (changed) {
                changed = false
                for (b in blocks - 1 downTo 0) {
                    val out = java.util.BitSet()
                    for (s in succ[b]) out.or(liveIn[s])
                    val ex = java.util.BitSet()
                    for (h in handlers[b]) ex.or(liveIn[h])
                    val inn = out.clone() as java.util.BitSet
                    inn.andNot(def[b])
                    inn.or(use[b])
                    inn.or(ex)
                    if (inn != liveIn[b] || out != liveOut[b] || ex != extra[b]) {
                        liveIn[b] = inn; liveOut[b] = out; extra[b] = ex
                        changed = true
                    }
                }
            }

            var removed = false
            for (b in 0 until blocks) {
                val live = liveOut[b].clone() as java.util.BitSet
                live.or(extra[b])
                for (i in end(b) - 1 downTo starts[b]) {
                    val x = insns[i]
                    if (isStore(x)) {
                        val v = (x as VarInsnNode).`var`
                        if (!live.get(v)) {
                            removed = true
                            val previous = if (i > starts[b]) insns[i - 1] else null
                            if (previous != null && isPush(previous) && previous !is LabelNode) {
                                body.instructions.remove(previous)
                                body.instructions.remove(x)
                            } else {
                                body.instructions.set(x, InsnNode(if (x.opcode == LSTORE) POP2 else POP))
                            }
                            continue
                        }
                        live.clear(v)
                        live.or(extra[b])
                    } else if (isLoad(x)) {
                        live.set((x as VarInsnNode).`var`)
                    }
                }
            }
            return liveIn[0] to removed
        }

        private fun storeFor(load: Int) = when (load) {
            ILOAD -> ISTORE
            LLOAD -> LSTORE
            FLOAD -> FSTORE
            DLOAD -> DSTORE
            else -> ASTORE
        }

        // ---- try ranges ----------------------------------------------------------------------------------------

        fun computeHandlers() {
            handlersAt = arrayOfNulls(n)
            val tries = code.tryStmts.orEmpty()
            if (tries.isEmpty()) return
            val starts = IntArray(tries.size) { labelIndex[tries[it].start] ?: throw Unsupported("try start label") }
            val ends = IntArray(tries.size) { labelIndex[tries[it].end] ?: throw Unsupported("try end label") }
            var current: IntArray? = null
            var dirty = true
            for (i in 0 until n) {
                if (stmts[i] is DexLabelStmtNode) dirty = true
                if (dirty) {
                    val active = tries.indices.filter { starts[it] <= i && i < ends[it] }
                    current = if (active.isEmpty()) null else active.toIntArray()
                    dirty = false
                }
                handlersAt[i] = current
            }
        }

        // ---- the data flow: a category per register at each label ----------------------------------------------

        fun initialState(): State {
            val st = State(nRegs + 1)
            var reg = firstParam
            if (!isStatic) {
                st.set(reg, REF, id(method.owner))
                reg++
            }
            for (t in paramTypes) {
                when (kindOf(t)) {
                    WIDE_KIND -> { st.setWide(reg); reg += 2 }
                    REF_KIND -> { st.set(reg, REF, id(t)); reg++ }
                    else -> { st.set(reg, INT); reg++ }
                }
            }
            return st
        }

        fun dataflow() {
            val init = initialState()
            if (n > 0 && stmts[0] is DexLabelStmtNode) mergeInto(0, init) else runBlock(0, init)
            while (work.isNotEmpty()) {
                val l = work.removeFirst()
                runBlock(l, entry[l]!!.copy())
            }
        }


        fun mergeInto(idx: Int, st: State) {
            val e = entry[idx]
            if (e == null) {
                entry[idx] = st.copy()
                work.addLast(idx)
            } else if (e.mergeFrom(st)) {
                work.addLast(idx)
            }
        }

        fun runBlock(start: Int, st: State) {
            var i = start
            while (i < n) {
                val s = stmts[i]
                if (s is DexLabelStmtNode) {
                    if (i != start) {
                        mergeInto(i, st)
                        return
                    }
                    i++
                    continue
                }
                if (consumed[i]) { i++; continue }
                if (!step(i, s, st)) return
                i++
            }
        }

        // ---- the code ------------------------------------------------------------------------------------------

        fun emit() {
            val o = out!!
            var st = State(nRegs + 1)
            var reachable = true
            // The first label may start the code (reachable by falling in from the top).
            st = initialState()
            // The JVM's stack at an exception handler holds the exception: a handler's first statement takes it.
            val handlerLabels = IdentityHashMap<DexLabel, Boolean>()
            for (t in code.tryStmts.orEmpty()) for (h in t.handler) handlerLabels[h] = true
            for (i in 0 until n) {
                val s = stmts[i]
                if (s is DexLabelStmtNode) {
                    val e = entry[i]
                    o.visitLabel(label(s.label))
                    labelPos[s.label] = emitted
                    if (e != null) {
                        st = e.copy()
                        reachable = true
                        if (handlerLabels.containsKey(s.label)) {
                            var j = i + 1
                            while (j < n && stmts[j] is DexLabelStmtNode) j++
                            if (j >= n || stmts[j].op != Op.MOVE_EXCEPTION) o.visitInsn(POP).also { emitted++ }
                        }
                    } else {
                        reachable = false
                    }
                    continue
                }
                if (!reachable || consumed[i]) continue
                reachable = step(i, s, st)
            }
            for (t in code.tryStmts.orEmpty()) {
                val from = labelPos[t.start] ?: continue
                val to = labelPos[t.end] ?: continue
                if (from >= to) continue
                for (k in t.handler.indices) {
                    val h = labelIndex[t.handler[k]] ?: continue
                    if (entry[h] == null) continue
                    val type = t.type[k]
                    o.visitTryCatchBlock(label(t.start), label(t.end), label(t.handler[k]), type?.let { internal(it) })
                }
            }
        }

        private fun storeOp(kind: Int) = when (kind) {
            INT_KIND -> ISTORE
            REF_KIND -> ASTORE
            else -> LSTORE
        }

        // ---- emission helpers (no-ops in the data flow pass) -----------------------------------------------------

        inline fun e(block: MethodNode.() -> Unit) {
            val o = out ?: return
            o.block()
            emitted++
        }

        fun ldI(r: Int) = e { visitVarInsn(ILOAD, slot(INT_KIND, r)) }
        fun stI(r: Int) = e { visitVarInsn(ISTORE, slot(INT_KIND, r)) }
        fun ldR(r: Int) = e { visitVarInsn(ALOAD, slot(REF_KIND, r)) }
        fun stR(r: Int) = e { visitVarInsn(ASTORE, slot(REF_KIND, r)) }
        fun ldL(r: Int) = e { visitVarInsn(LLOAD, slot(WIDE_KIND, r)) }
        fun stL(r: Int) = e { visitVarInsn(LSTORE, slot(WIDE_KIND, r)) }
        fun ldF(r: Int) { ldI(r); e { visitMethodInsn(INVOKESTATIC, "java/lang/Float", "intBitsToFloat", "(I)F", false) } }
        fun stF(r: Int) { e { visitMethodInsn(INVOKESTATIC, "java/lang/Float", "floatToRawIntBits", "(F)I", false) }; stI(r) }
        fun ldD(r: Int) { ldL(r); e { visitMethodInsn(INVOKESTATIC, "java/lang/Double", "longBitsToDouble", "(J)D", false) } }
        fun stD(r: Int) { e { visitMethodInsn(INVOKESTATIC, "java/lang/Double", "doubleToRawLongBits", "(D)J", false) }; stL(r) }
        fun ins(opcode: Int) = e { visitInsn(opcode) }

        fun pushInt(v: Int) = e {
            when (v) {
                in -1..5 -> visitInsn(ICONST_0 + v)
                in Byte.MIN_VALUE..Byte.MAX_VALUE -> visitIntInsn(BIPUSH, v)
                in Short.MIN_VALUE..Short.MAX_VALUE -> visitIntInsn(SIPUSH, v)
                else -> visitLdcInsn(v)
            }
        }

        fun pushLong(v: Long) = e {
            when (v) {
                0L -> visitInsn(LCONST_0)
                1L -> visitInsn(LCONST_1)
                else -> visitLdcInsn(v)
            }
        }

        /** Loads register [r] as a value of descriptor [d] (what a call parameter or a field takes). */
        fun ldTyped(d: String, r: Int, st: State) {
            when (d[0]) {
                'J' -> ldL(r)
                'D' -> ldD(r)
                'F' -> ldF(r)
                'L', '[' -> ldRef(r, d, st)
                else -> ldI(r)
            }
        }

        /**
         * Loads a reference that is to be used as [want]. Dex is checked by a verifier that lets interface types and
         * merged types through, the JVM's is not: when this register's type is not known to be [want], the value is
         * cast (and kept cast in the register, for the uses after).
         */
        fun ldRef(r: Int, want: String, st: State) {
            ldR(r)
            if (out == null || want == "Ljava/lang/Object;") return
            val known = st.cat[r].toInt() == REF && st.dsc[r] != 0
            if (st.cat[r].toInt() == ZERO || (known && (descs[st.dsc[r]] == want || descs[st.dsc[r]].startsWith("N")))) return
            e { visitTypeInsn(CHECKCAST, internal(want)) }
            if (known) return // maybe a subtype of [want]: casting the register itself would lose that
            e { visitInsn(DUP) }
            stR(r)
            st.set(r, REF, id(want))
        }

        /** Stores the JVM value on the stack, of descriptor [d], into register [r]; the register's state follows. */
        fun stTyped(d: String, r: Int, st: State) {
            when (d[0]) {
                'J' -> { stL(r); st.setWide(r) }
                'D' -> { stD(r); st.setWide(r) }
                'F' -> { stF(r); st.set(r, INT) }
                'L', '[' -> { stR(r); st.set(r, REF, id(d)) }
                else -> { stI(r); st.set(r, INT) }
            }
        }

        fun kindOf(d: String) = when (d[0]) {
            'J', 'D' -> WIDE_KIND
            'L', '[' -> REF_KIND
            else -> INT_KIND
        }

        fun internal(desc: String): String = if (desc.startsWith("L") && desc.endsWith(";")) desc.substring(1, desc.length - 1) else desc

        fun arrayDesc(st: State, r: Int): String = descs[st.dsc[r]].takeIf { it.startsWith("[") } ?: ""

        // ---- one statement ---------------------------------------------------------------------------------------

        fun canThrow(op: Op): Boolean = when (op) {
            Op.INVOKE_VIRTUAL, Op.INVOKE_SUPER, Op.INVOKE_DIRECT, Op.INVOKE_STATIC, Op.INVOKE_INTERFACE,
            Op.INVOKE_VIRTUAL_RANGE, Op.INVOKE_SUPER_RANGE, Op.INVOKE_DIRECT_RANGE, Op.INVOKE_STATIC_RANGE,
            Op.INVOKE_INTERFACE_RANGE, Op.NEW_INSTANCE, Op.NEW_ARRAY, Op.FILLED_NEW_ARRAY, Op.FILLED_NEW_ARRAY_RANGE,
            Op.FILL_ARRAY_DATA, Op.THROW, Op.CHECK_CAST, Op.MONITOR_ENTER, Op.MONITOR_EXIT, Op.ARRAY_LENGTH,
            Op.CONST_STRING, Op.CONST_STRING_JUMBO, Op.CONST_CLASS -> true
            else -> {
                val name = op.name
                name.startsWith("AGET") || name.startsWith("APUT") || name.startsWith("IGET") || name.startsWith("IPUT") ||
                    name.startsWith("SGET") || name.startsWith("SPUT") ||
                    ((name.startsWith("DIV_") || name.startsWith("REM_")) && (name.contains("INT") || name.contains("LONG")))
            }
        }

        /** Applies [s] to [st] (and emits it, when out is set); false when execution does not go on to the next one. */
        fun step(i: Int, s: DexStmtNode, st: State): Boolean {
            // A handler sees what the JVM sees: the locals at every point of its try range, not only at the calls that
            // can throw (ASM merges the start and the end of each basic block of the range into the handler).
            val active = if (out == null) handlersAt[i] else null
            if (active != null) mergeHandlers(active, st)
            val goesOn = stepBody(i, s, st)
            if (active != null) mergeHandlers(active, st)
            return goesOn
        }

        fun mergeHandlers(active: IntArray, st: State) {
            for (ti in active) for (h in code.tryStmts[ti].handler) mergeInto(labelIndex[h]!!, st)
        }

        fun stepBody(i: Int, s: DexStmtNode, st: State): Boolean {
            val op = s.op
            when (s) {
                is Stmt1RNode -> return step1(i, s, st)
                is Stmt2RNode -> step2(s, st)
                is Stmt3RNode -> step3(s, st)
                is Stmt2R1NNode -> stepLit(s, st)
                is ConstStmtNode -> stepConst(s, st)
                is TypeStmtNode -> stepType(s, st)
                is FieldStmtNode -> stepField(s, st)
                is MethodStmtNode -> stepInvoke(i, s, st)
                is FilledNewArrayStmtNode -> stepFilled(i, s, st)
                is FillArrayDataStmtNode -> stepFillData(s, st)
                is JumpStmtNode -> return stepJump(s, st)
                is PackedSwitchStmtNode -> stepSwitch(s.labels, s.a, intArrayOf(), s.firstCase, true, st)
                is SparseSwitchStmtNode -> stepSwitch(s.labels, s.a, s.cases, 0, false, st)
                else -> when (op) {
                    Op.NOP -> {}
                    Op.RETURN_VOID -> { ins(RETURN); return false }
                    else -> throw Unsupported("statement $op")
                }
            }
            return true
        }

        fun step1(i: Int, s: Stmt1RNode, st: State): Boolean {
            val a = s.a
            when (s.op) {
                Op.RETURN -> {
                    ldTyped(returnType, a, st)
                    ins(if (returnType == "F") FRETURN else IRETURN)
                    return false
                }
                Op.RETURN_WIDE -> {
                    if (returnType == "D") { ldD(a); ins(DRETURN) } else { ldL(a); ins(LRETURN) }
                    return false
                }
                Op.RETURN_OBJECT -> { ldRef(a, returnType, st); ins(ARETURN); return false }
                Op.THROW -> { ldR(a); ins(ATHROW); return false }
                Op.MONITOR_ENTER -> { ldR(a); ins(MONITORENTER) }
                Op.MONITOR_EXIT -> { ldR(a); ins(MONITOREXIT) }
                Op.MOVE_EXCEPTION -> {
                    stR(a)
                    st.set(a, REF, id("Ljava/lang/Throwable;"))
                }
                Op.MOVE_RESULT, Op.MOVE_RESULT_WIDE, Op.MOVE_RESULT_OBJECT -> throw Unsupported("move-result without a call")
                else -> throw Unsupported("statement ${s.op}")
            }
            return true
        }

        fun step2(s: Stmt2RNode, st: State) {
            val a = s.a
            val b = s.b
            val name = s.op.name
            when (s.op) {
                Op.MOVE, Op.MOVE_FROM16, Op.MOVE_16 -> {
                    if (st.cat[b].toInt() == ZERO) {
                        ldI(b); stI(a); ldR(b); stR(a)
                        st.set(a, ZERO)
                    } else {
                        ldI(b); stI(a)
                        st.set(a, INT)
                    }
                }
                Op.MOVE_WIDE, Op.MOVE_WIDE_FROM16, Op.MOVE_WIDE_16 -> { ldL(b); stL(a); st.setWide(a) }
                Op.MOVE_OBJECT, Op.MOVE_OBJECT_FROM16, Op.MOVE_OBJECT_16 -> {
                    val d = st.dsc[b]
                    ldR(b); stR(a)
                    st.set(a, REF, d)
                }
                Op.ARRAY_LENGTH -> { ldR(b); ins(ARRAYLENGTH); stI(a); st.set(a, INT) }
                Op.NEG_INT -> { ldI(b); ins(INEG); stI(a); st.set(a, INT) }
                Op.NOT_INT -> { ldI(b); pushInt(-1); ins(IXOR); stI(a); st.set(a, INT) }
                Op.NEG_LONG -> { ldL(b); ins(LNEG); stL(a); st.setWide(a) }
                Op.NOT_LONG -> { ldL(b); pushLong(-1); ins(LXOR); stL(a); st.setWide(a) }
                Op.NEG_FLOAT -> { ldF(b); ins(FNEG); stF(a); st.set(a, INT) }
                Op.NEG_DOUBLE -> { ldD(b); ins(DNEG); stD(a); st.setWide(a) }
                Op.INT_TO_BYTE -> { ldI(b); ins(I2B); stI(a); st.set(a, INT) }
                Op.INT_TO_CHAR -> { ldI(b); ins(I2C); stI(a); st.set(a, INT) }
                Op.INT_TO_SHORT -> { ldI(b); ins(I2S); stI(a); st.set(a, INT) }
                else -> {
                    if (name.contains("_TO_")) {
                        convert(name, a, b, st)
                    } else if (name.endsWith("_2ADDR")) {
                        arith(name.removeSuffix("_2ADDR"), a, a, b, st)
                    } else {
                        throw Unsupported("statement ${s.op}")
                    }
                }
            }
        }

        fun typeChar(word: String) = when (word) {
            "INT" -> 'I'
            "LONG" -> 'J'
            "FLOAT" -> 'F'
            else -> 'D'
        }

        fun ldT(t: Char, r: Int) = when (t) { 'I' -> ldI(r); 'J' -> ldL(r); 'F' -> ldF(r); else -> ldD(r) }

        fun stT(t: Char, r: Int, st: State) = when (t) {
            'I' -> { stI(r); st.set(r, INT) }
            'F' -> { stF(r); st.set(r, INT) }
            'J' -> { stL(r); st.setWide(r) }
            else -> { stD(r); st.setWide(r) }
        }

        fun convert(name: String, a: Int, b: Int, st: State) {
            val (from, to) = name.split("_TO_")
            val f = typeChar(from)
            val t = typeChar(to)
            ldT(f, b)
            ins(
                when ("$f$t") {
                    "IJ" -> I2L; "IF" -> I2F; "ID" -> I2D
                    "JI" -> L2I; "JF" -> L2F; "JD" -> L2D
                    "FI" -> F2I; "FJ" -> F2L; "FD" -> F2D
                    "DI" -> D2I; "DJ" -> D2L; "DF" -> D2F
                    else -> throw Unsupported("conversion $name")
                },
            )
            stT(t, a, st)
        }

        /** `dest = x op y` for registers, [name] like `ADD_INT` (no suffix). */
        fun arith(name: String, dest: Int, x: Int, y: Int, st: State) {
            val (word, type) = name.split("_")
            val t = typeChar(type)
            val shift = word == "SHL" || word == "SHR" || word == "USHR"
            ldT(t, x)
            if (shift) ldI(y) else ldT(t, y)
            ins(arithOp(word, t))
            stT(t, dest, st)
        }

        fun arithOp(word: String, t: Char): Int {
            val index = when (t) { 'I' -> 0; 'J' -> 1; 'F' -> 2; else -> 3 }
            return when (word) {
                "ADD" -> IADD + index
                "SUB" -> ISUB + index
                "MUL" -> IMUL + index
                "DIV" -> IDIV + index
                "REM" -> IREM + index
                "AND" -> IAND + index
                "OR" -> IOR + index
                "XOR" -> IXOR + index
                "SHL" -> ISHL + index
                "SHR" -> ISHR + index
                "USHR" -> IUSHR + index
                else -> throw Unsupported("arithmetic $word")
            }
        }

        fun step3(s: Stmt3RNode, st: State) {
            val a = s.a
            val b = s.b
            val c = s.c
            when (s.op) {
                Op.CMPL_FLOAT -> { ldF(b); ldF(c); ins(FCMPL); stI(a); st.set(a, INT) }
                Op.CMPG_FLOAT -> { ldF(b); ldF(c); ins(FCMPG); stI(a); st.set(a, INT) }
                Op.CMPL_DOUBLE -> { ldD(b); ldD(c); ins(DCMPL); stI(a); st.set(a, INT) }
                Op.CMPG_DOUBLE -> { ldD(b); ldD(c); ins(DCMPG); stI(a); st.set(a, INT) }
                Op.CMP_LONG -> { ldL(b); ldL(c); ins(LCMP); stI(a); st.set(a, INT) }
                Op.AGET -> {
                    ldR(b); ldI(c)
                    if (arrayDesc(st, b).startsWith("[F")) { ins(FALOAD); stF(a) } else { ins(IALOAD); stI(a) }
                    st.set(a, INT)
                }
                Op.AGET_WIDE -> {
                    ldR(b); ldI(c)
                    if (arrayDesc(st, b).startsWith("[D")) { ins(DALOAD); stD(a) } else { ins(LALOAD); stL(a) }
                    st.setWide(a)
                }
                Op.AGET_OBJECT -> {
                    val elem = arrayDesc(st, b).let { if (it.length > 1) it.substring(1) else "" }
                    ldR(b); ldI(c); ins(AALOAD); stR(a)
                    st.set(a, REF, if (elem.isEmpty()) 0 else id(elem))
                }
                Op.AGET_BOOLEAN, Op.AGET_BYTE -> { ldR(b); ldI(c); ins(BALOAD); stI(a); st.set(a, INT) }
                Op.AGET_CHAR -> { ldR(b); ldI(c); ins(CALOAD); stI(a); st.set(a, INT) }
                Op.AGET_SHORT -> { ldR(b); ldI(c); ins(SALOAD); stI(a); st.set(a, INT) }
                Op.APUT -> {
                    ldR(b); ldI(c)
                    if (arrayDesc(st, b).startsWith("[F")) { ldF(a); ins(FASTORE) } else { ldI(a); ins(IASTORE) }
                }
                Op.APUT_WIDE -> {
                    ldR(b); ldI(c)
                    if (arrayDesc(st, b).startsWith("[D")) { ldD(a); ins(DASTORE) } else { ldL(a); ins(LASTORE) }
                }
                Op.APUT_OBJECT -> { ldR(b); ldI(c); ldR(a); ins(AASTORE) }
                Op.APUT_BOOLEAN, Op.APUT_BYTE -> { ldR(b); ldI(c); ldI(a); ins(BASTORE) }
                Op.APUT_CHAR -> { ldR(b); ldI(c); ldI(a); ins(CASTORE) }
                Op.APUT_SHORT -> { ldR(b); ldI(c); ldI(a); ins(SASTORE) }
                else -> arith(s.op.name, a, b, c, st)
            }
        }

        fun stepLit(s: Stmt2R1NNode, st: State) {
            val name = s.op.name
            if (name.startsWith("RSUB")) {
                pushInt(s.content); ldI(s.srcReg); ins(ISUB)
            } else {
                ldI(s.srcReg); pushInt(s.content)
                ins(arithOp(name.substringBefore('_'), 'I'))
            }
            stI(s.distReg)
            st.set(s.distReg, INT)
        }

        fun stepConst(s: ConstStmtNode, st: State) {
            val a = s.a
            when (s.op) {
                Op.CONST_4, Op.CONST_16, Op.CONST, Op.CONST_HIGH16 -> {
                    val v = (s.value as Number).toInt()
                    if (v == 0) {
                        pushInt(0); stI(a); e { visitInsn(ACONST_NULL) }; stR(a)
                        st.set(a, ZERO)
                    } else {
                        pushInt(v); stI(a)
                        st.set(a, INT)
                    }
                }
                Op.CONST_WIDE_16, Op.CONST_WIDE_32, Op.CONST_WIDE, Op.CONST_WIDE_HIGH16 -> {
                    pushLong((s.value as Number).toLong()); stL(a)
                    st.setWide(a)
                }
                Op.CONST_STRING, Op.CONST_STRING_JUMBO -> {
                    e { visitLdcInsn(s.value as String) }; stR(a)
                    st.set(a, REF, id("Ljava/lang/String;"))
                }
                Op.CONST_CLASS -> {
                    e { visitLdcInsn(Type.getType((s.value as DexType).desc)) }; stR(a)
                    st.set(a, REF, id("Ljava/lang/Class;"))
                }
                else -> throw Unsupported("constant ${s.op}")
            }
        }

        fun stepType(s: TypeStmtNode, st: State) {
            val a = s.a
            when (s.op) {
                Op.NEW_INSTANCE -> {
                    e { visitTypeInsn(NEW, internal(s.type)) }; stR(a)
                    st.set(a, REF, id("N" + s.type))
                }
                Op.CHECK_CAST -> {
                    ldR(a); e { visitTypeInsn(CHECKCAST, internal(s.type)) }; stR(a)
                    st.set(a, REF, id(s.type))
                }
                Op.INSTANCE_OF -> {
                    ldR(s.b); e { visitTypeInsn(INSTANCEOF, internal(s.type)) }; stI(a)
                    st.set(a, INT)
                }
                Op.NEW_ARRAY -> {
                    ldI(s.b); newArray(s.type); stR(a)
                    st.set(a, REF, id(s.type))
                }
                else -> throw Unsupported("statement ${s.op}")
            }
        }

        /** Creates an array of descriptor [arrayType] with the length on the stack. */
        fun newArray(arrayType: String) = e {
            val elem = arrayType.substring(1)
            when (elem[0]) {
                'Z' -> visitIntInsn(NEWARRAY, T_BOOLEAN)
                'B' -> visitIntInsn(NEWARRAY, T_BYTE)
                'S' -> visitIntInsn(NEWARRAY, T_SHORT)
                'C' -> visitIntInsn(NEWARRAY, T_CHAR)
                'I' -> visitIntInsn(NEWARRAY, T_INT)
                'F' -> visitIntInsn(NEWARRAY, T_FLOAT)
                'J' -> visitIntInsn(NEWARRAY, T_LONG)
                'D' -> visitIntInsn(NEWARRAY, T_DOUBLE)
                else -> visitTypeInsn(ANEWARRAY, internal(elem))
            }
        }

        fun stepField(s: FieldStmtNode, st: State) {
            val f = s.field
            val owner = internal(f.owner)
            val name = s.op.name
            when {
                name.startsWith("IGET") -> {
                    ldRef(s.b, f.owner, st); e { visitFieldInsn(GETFIELD, owner, f.name, f.type) }; stTyped(f.type, s.a, st)
                }
                name.startsWith("SGET") -> {
                    e { visitFieldInsn(GETSTATIC, owner, f.name, f.type) }; stTyped(f.type, s.a, st)
                }
                name.startsWith("IPUT") -> {
                    ldRef(s.b, f.owner, st); ldTyped(f.type, s.a, st); e { visitFieldInsn(PUTFIELD, owner, f.name, f.type) }
                }
                name.startsWith("SPUT") -> {
                    ldTyped(f.type, s.a, st); e { visitFieldInsn(PUTSTATIC, owner, f.name, f.type) }
                }
                else -> throw Unsupported("statement ${s.op}")
            }
        }

        /** The index of the move-result after the call at [i], skipping labels; -1 when its value is dropped. */
        fun resultOf(i: Int): Int {
            var j = i + 1
            while (j < n && stmts[j] is DexLabelStmtNode) j++
            if (j >= n) return -1
            return when (stmts[j].op) {
                Op.MOVE_RESULT, Op.MOVE_RESULT_WIDE, Op.MOVE_RESULT_OBJECT -> j
                else -> -1
            }
        }

        fun stepInvoke(i: Int, s: MethodStmtNode, st: State) {
            val m = s.method
            val op = s.op
            val args = s.args
            val isStaticCall = op == Op.INVOKE_STATIC || op == Op.INVOKE_STATIC_RANGE
            var owner = internal(m.owner)
            var k = 0
            if (!isStaticCall) {
                // (A constructor's receiver is not yet an object of a type to cast to.)
                if (m.name == "<init>") ldR(args[0]) else ldRef(args[0], m.owner, st)
                k = 1
            }
            for (t in m.parameterTypes) {
                ldTyped(t, args[k], st)
                k += if (t == "J" || t == "D") 2 else 1
            }
            val opcode = when (op) {
                Op.INVOKE_VIRTUAL, Op.INVOKE_VIRTUAL_RANGE -> INVOKEVIRTUAL
                Op.INVOKE_SUPER, Op.INVOKE_SUPER_RANGE, Op.INVOKE_DIRECT, Op.INVOKE_DIRECT_RANGE -> INVOKESPECIAL
                Op.INVOKE_STATIC, Op.INVOKE_STATIC_RANGE -> INVOKESTATIC
                Op.INVOKE_INTERFACE, Op.INVOKE_INTERFACE_RANGE -> INVOKEINTERFACE
                else -> throw Unsupported("call $op")
            }
            if (m.name == "<init>" && (op == Op.INVOKE_DIRECT || op == Op.INVOKE_DIRECT_RANGE)) {
                // R8 removes constructors that only call their superclass's: see Dex2JarConverter.ForeignConstructors.
                val recv = args[0]
                val d = descs[st.dsc[recv]]
                val newType = if (d.startsWith("N")) d.substring(1) else null
                val thisClass = if (!isStatic && recv == firstParam && method.name == "<init>") method.owner else null
                owner = internal(foreign.retargetInit(newType, thisClass, m.owner, m.desc))
            }
            e { visitMethodInsn(opcode, owner, m.name, m.desc, opcode == INVOKEINTERFACE) }
            if (m.name == "<init>" && (op == Op.INVOKE_DIRECT || op == Op.INVOKE_DIRECT_RANGE)) {
                // The object is initialised: every register holding it now has its plain type.
                val before = descs[st.dsc[args[0]]]
                if (before.startsWith("N")) {
                    val uninit = id(before)
                    val plain = id(before.substring(1))
                    for (r in 0 until st.cat.size) if (st.cat[r].toInt() == REF && st.dsc[r] == uninit) st.dsc[r] = plain
                }
            }
            val ret = m.returnType
            val result = resultOf(i)
            if (ret == "V") return
            if (result < 0) {
                ins(if (ret == "J" || ret == "D") POP2 else POP)
            } else {
                consumed[result] = true
                stTyped(ret, (stmts[result] as Stmt1RNode).a, st)
            }
        }

        fun stepFilled(i: Int, s: FilledNewArrayStmtNode, st: State) {
            val type = s.type
            pushInt(s.args.size)
            newArray(type)
            val elem = type[1]
            for ((idx, r) in s.args.withIndex()) {
                ins(DUP); pushInt(idx)
                when (elem) {
                    'F' -> { ldF(r); ins(FASTORE) }
                    'J' -> { ldL(r); ins(LASTORE) }
                    'D' -> { ldD(r); ins(DASTORE) }
                    'L', '[' -> { ldR(r); ins(AASTORE) }
                    'Z', 'B' -> { ldI(r); ins(BASTORE) }
                    'C' -> { ldI(r); ins(CASTORE) }
                    'S' -> { ldI(r); ins(SASTORE) }
                    else -> { ldI(r); ins(IASTORE) }
                }
            }
            val result = resultOf(i)
            if (result < 0) {
                ins(POP)
            } else {
                consumed[result] = true
                val a = (stmts[result] as Stmt1RNode).a
                stR(a)
                st.set(a, REF, id(type))
            }
        }

        fun stepFillData(s: FillArrayDataStmtNode, st: State) {
            val desc = arrayDesc(st, s.ra)
            val array = s.array
            val length = java.lang.reflect.Array.getLength(array)
            ldR(s.ra)
            for (idx in 0 until length) {
                val v = java.lang.reflect.Array.get(array, idx) as Number
                ins(DUP); pushInt(idx)
                when {
                    array is LongArray && desc.startsWith("[D") -> { e { visitLdcInsn(java.lang.Double.longBitsToDouble(v.toLong())) }; ins(DASTORE) }
                    array is LongArray -> { pushLong(v.toLong()); ins(LASTORE) }
                    array is IntArray && desc.startsWith("[F") -> { e { visitLdcInsn(java.lang.Float.intBitsToFloat(v.toInt())) }; ins(FASTORE) }
                    array is IntArray -> { pushInt(v.toInt()); ins(IASTORE) }
                    array is ShortArray -> { pushInt(v.toInt()); ins(if (desc.startsWith("[C")) CASTORE else SASTORE) }
                    array is ByteArray -> { pushInt(v.toInt()); ins(BASTORE) }
                    else -> throw Unsupported("array data of ${array.javaClass.simpleName}")
                }
            }
            ins(POP)
        }

        fun stepJump(s: JumpStmtNode, st: State): Boolean {
            val target = labelIndex[s.label] ?: throw Unsupported("jump target")
            if (out == null) mergeInto(target, st)
            val l = label(s.label)
            val name = s.op.name
            if (s.op == Op.GOTO || s.op == Op.GOTO_16 || s.op == Op.GOTO_32) {
                e { visitJumpInsn(GOTO, l) }
                return false
            }
            val zero = name.endsWith("Z")
            val a = s.a
            val b = s.b
            val ref = st.cat[a].toInt() == REF || (!zero && st.cat[b].toInt() == REF)
            val cmp = name.removePrefix("IF_").removeSuffix("Z")
            if (ref) {
                if (zero) {
                    ldR(a)
                    e { visitJumpInsn(if (cmp == "EQ") IFNULL else IFNONNULL, l) }
                } else {
                    ldR(a); ldR(b)
                    e { visitJumpInsn(if (cmp == "EQ") IF_ACMPEQ else IF_ACMPNE, l) }
                }
            } else if (zero) {
                ldI(a)
                e { visitJumpInsn(zeroJump(cmp), l) }
            } else {
                ldI(a); ldI(b)
                e { visitJumpInsn(zeroJump(cmp) + (IF_ICMPEQ - IFEQ), l) }
            }
            return true
        }

        fun zeroJump(cmp: String) = when (cmp) {
            "EQ" -> IFEQ
            "NE" -> IFNE
            "LT" -> IFLT
            "GE" -> IFGE
            "GT" -> IFGT
            else -> IFLE
        }

        fun stepSwitch(labels: Array<DexLabel>, reg: Int, keys: IntArray, first: Int, packed: Boolean, st: State) {
            if (out == null) for (l in labels) mergeInto(labelIndex[l] ?: throw Unsupported("switch target"), st)
            ldI(reg)
            val dflt = Label()
            e {
                val targets = Array(labels.size) { label(labels[it]) }
                if (packed) visitTableSwitchInsn(first, first + labels.size - 1, dflt, *targets)
                else visitLookupSwitchInsn(dflt, keys, targets)
                visitLabel(dflt)
            }
        }
    }

    private companion object {
        // Register categories.
        const val UNSET = 0
        const val INT = 1
        const val REF = 2

        /** `const 0`: an int or null, both locals are zero. */
        const val ZERO = 3
        const val WIDE = 4
        const val HIGH = 5

        // Kinds of JVM local a register has.
        const val INT_KIND = 0
        const val REF_KIND = 1
        const val WIDE_KIND = 2

    }
}
