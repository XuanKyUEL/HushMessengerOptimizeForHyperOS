package app.hushmessenger.patches.controls

import app.hushmessenger.patches.CompatMirror
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.DexFileFactory
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val OVERLAY_LAYOUT = "Lcom/facebook/widget/OverlayLayout;"
private const val CUSTOM_LAYOUT = "LX/0Cb;"
private const val VIEW_GROUP = "Landroid/view/ViewGroup;"
private const val TOUCH = "dispatchTouchEvent(Landroid/view/MotionEvent;)Z"

/** The key dispatch as 590 has it, without its null check: three registers, so v0 is its own. */
private val KEYS_BODY = """
    invoke-super {p0, p1}, $VIEW_GROUP->dispatchKeyEvent(Landroid/view/KeyEvent;)Z
    move-result v0
    return v0
""".trimIndent()

private val RELEASE_BODY = """
    const-string v1, "$CHAT_HEAD_BACK_REASON"
    const/4 v2, 0x1
    return v2
""".trimIndent()

private fun keys(registers: Int = 3, flags: Int = AccessFlags.PUBLIC.value) = fixtureMethod(CHAT_HEAD_KEYS, KEYS_BODY, registers, flags)
private fun release(body: String = RELEASE_BODY) = fixtureMethod(CHAT_HEAD_KEY_UP, body, registers = 6)
private fun touches(owner: String, flags: Int = AccessFlags.PUBLIC.value) =
    fixtureMethod("$owner->$TOUCH", "const/4 v0, 0x0\nreturn v0", registers = 3, flags = flags)

/** The open chat head's view and the two layouts Messenger puts between it and ViewGroup. */
private fun window(
    methods: List<Method> = listOf(keys(), release()),
    layoutMethods: List<Method> = emptyList(),
    layoutSuper: String = VIEW_GROUP,
): List<MutableClass> = listOf(
    fixtureClass(CHAT_HEADS_FULL_VIEW, methods, superclass = OVERLAY_LAYOUT),
    fixtureClass(OVERLAY_LAYOUT, superclass = CUSTOM_LAYOUT),
    fixtureClass(CUSTOM_LAYOUT, layoutMethods, superclass = layoutSuper),
)

private fun problem(classes: List<ClassDef>): String? {
    val byType = classes.associateBy { it.type }
    return chatHeadBackProblem(byType[CHAT_HEADS_FULL_VIEW]) { byType[it] }
}

private fun Method.code() = implementation!!.instructions.toList()

class ChatHeadBackTest {
    @Test fun messengersChatHeadWindowIsTaken() {
        for ((case, classes) in mapOf(
            "as built" to window(),
            "a touch override on the way that can be called through" to window(layoutMethods = listOf(touches(CUSTOM_LAYOUT))),
        )) {
            assertNull(problem(classes), case)
            assertEquals(emptyList(), CompatMirror.chatHeadBackProblems(classes), case)
        }
    }

    @Test fun aChangedWindowIsRefusedByThePatchAndTheReport() {
        val final = AccessFlags.PUBLIC.value or AccessFlags.FINAL.value
        val cases = mapOf(
            "no window view" to window().drop(1),
            "no key dispatch" to window(listOf(release())),
            "a static key dispatch" to window(listOf(keys(flags = AccessFlags.PUBLIC.value or AccessFlags.STATIC.value), release())),
            "no key release" to window(listOf(keys())),
            "a release that doesn't answer back" to window(listOf(keys(), release(RELEASE_BODY.replace(CHAT_HEAD_BACK_REASON, "menu_button")))),
            "touches taken already" to window(listOf(keys(), release(), touches(CHAT_HEADS_FULL_VIEW))),
            "a final touch dispatch above" to window(layoutMethods = listOf(touches(CUSTOM_LAYOUT, final))),
            "not a ViewGroup" to window(layoutSuper = "Landroid/view/View;"),
        )
        for ((case, classes) in cases) {
            assertNotNull(problem(classes), case)
            assertTrue(CompatMirror.chatHeadBackProblems(classes).isNotEmpty(), case)
        }
    }

    @Test fun aKeyDispatchWithNoRegisterToSpareIsRefused() {
        val cramped = window(listOf(fixtureMethod(CHAT_HEAD_KEYS, "const/4 p1, 0x0\nreturn p1", registers = 2), release()))
        assertNotNull(problem(cramped))
        assertTrue(CompatMirror.chatHeadBackProblems(cramped).isNotEmpty())
    }

    @Test fun theWindowAsksTheExtensionFirst() {
        val view = window().first()
        val before = view.methods.single { it.hookId() == CHAT_HEAD_KEYS }.code()
        view.injectChatHeadBack()
        assertHooks(view, before, "synthetic")
    }

    @Test fun everySupportedBuildTakesTheHooks() {
        val root = System.getenv("HUSH_NATIVE_FIXTURES")
        assumeTrue(root != null, "Set HUSH_NATIVE_FIXTURES to the exact stock fixture directory")
        val apks = Files.list(Path.of(root!!)).use { it.filter { p -> p.toString().endsWith(".apk") }.sorted().toList() }
        assertEquals(controlProfiles.size, apks.size)
        for (apk in apks) {
            val dex = DexFileFactory.loadDexContainer(apk.toFile(), Opcodes.forApi(35))
            val classes = dex.dexEntryNames.flatMap { dex.getEntry(it)!!.dexFile.classes }
            assertNull(problem(classes), apk.fileName.toString())
            assertEquals(emptyList(), CompatMirror.chatHeadBackProblems(classes), apk.fileName.toString())
            val view = MutableClass(classes.single { it.type == CHAT_HEADS_FULL_VIEW })
            val before = view.methods.single { it.hookId() == CHAT_HEAD_KEYS }.code()
            view.injectChatHeadBack()
            assertHooks(view, before, apk.fileName.toString())
        }
    }

    private fun assertHooks(view: MutableClass, stockKeys: List<Any>, label: String) {
        // A key the extension drops ends here. Every other one goes to Messenger's untouched body.
        val keys = view.methods.single { it.hookId() == CHAT_HEAD_KEYS }
        val keyCode = keys.code()
        assertEquals(CHAT_HEAD_KEY_CALL, (keyCode[0] as ReferenceInstruction).reference.toString(), label)
        assertEquals(keys.implementation!!.registerCount - 2, (keyCode[0] as RegisterRangeInstruction).startRegister, label)
        assertEquals(2, (keyCode[0] as RegisterRangeInstruction).registerCount, label)
        assertEquals(listOf(Opcode.MOVE_RESULT, Opcode.IF_EQZ, Opcode.RETURN), keyCode.subList(1, 4).map { it.opcode }, label)
        assertTrue(keyCode.subList(1, 4).all { (it as OneRegisterInstruction).registerA == 0 }, label)
        assertEquals(keyCode[2].codeUnits + keyCode[3].codeUnits, (keyCode[2] as OffsetInstruction).codeOffset, label)
        assertEquals(stockKeys, keyCode.drop(4), label)

        // A touch the extension keeps answers true, and any other goes up to ViewGroup with the same arguments.
        val touch = view.methods.single { it.hookId() == CHAT_HEAD_TOUCHES }
        assertEquals(AccessFlags.PUBLIC.value, touch.accessFlags, label)
        assertEquals(3, touch.implementation!!.registerCount, label)
        val code = touch.code()
        assertEquals(listOf(Opcode.INVOKE_STATIC, Opcode.MOVE_RESULT, Opcode.IF_NEZ, Opcode.INVOKE_SUPER, Opcode.MOVE_RESULT, Opcode.RETURN),
            code.map { it.opcode }, label)
        assertEquals(CHAT_HEAD_TOUCH_CALL, (code[0] as ReferenceInstruction).reference.toString(), label)
        assertEquals("$VIEW_GROUP->$TOUCH", (code[3] as ReferenceInstruction).reference.toString(), label)
        for (call in listOf(code[0], code[3])) {
            call as FiveRegisterInstruction
            assertEquals(listOf(2, 1, 2), listOf(call.registerCount, call.registerC, call.registerD), label)
        }
        assertTrue(listOf(code[1], code[2], code[4], code[5]).all { (it as OneRegisterInstruction).registerA == 0 }, label)
        assertEquals(code.subList(2, 5).sumOf { it.codeUnits }, (code[2] as OffsetInstruction).codeOffset, label)
    }
}
