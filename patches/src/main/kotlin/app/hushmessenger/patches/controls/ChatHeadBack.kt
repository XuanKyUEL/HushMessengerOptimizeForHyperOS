package app.hushmessenger.patches.controls

import app.hushmessenger.patches.MessengerTarget
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter

/**
 * The back swipe in an open chat head, on phones that keep it for their home screen. The open chat is
 * [CHAT_HEADS_FULL_VIEW], the root view of its own window over other apps, and it goes back by itself when that window
 * gets KEYCODE_BACK. So the extension gets the window's touches to see the swipe, and its keys to drop a back the
 * system still sends for a swipe already answered.
 *
 * The view keeps its name in every build and nothing here is a Redex name, so this finds its targets when it patches
 * instead of reading them from the profile.
 */
private const val MOTION_EVENT = "Landroid/view/MotionEvent;"
private const val VIEW_GROUP = "Landroid/view/ViewGroup;"
private const val CHAT_HEAD_TOUCH = "dispatchTouchEvent($MOTION_EVENT)Z"
private const val CHAT_HEAD_BACK = "Lapp/hushmessenger/extension/ChatHeadBack;"
internal const val CHAT_HEAD_KEYS = "$CHAT_HEADS_FULL_VIEW->dispatchKeyEvent(Landroid/view/KeyEvent;)Z"
internal const val CHAT_HEAD_TOUCHES = "$CHAT_HEADS_FULL_VIEW->$CHAT_HEAD_TOUCH"
internal const val CHAT_HEAD_KEY_UP = "$CHAT_HEADS_FULL_VIEW->onKeyUp(ILandroid/view/KeyEvent;)Z"
internal const val CHAT_HEAD_TOUCH_CALL = "$CHAT_HEAD_BACK->touch(Landroid/view/View;$MOTION_EVENT)Z"
internal const val CHAT_HEAD_KEY_CALL = "$CHAT_HEAD_BACK->key(Landroid/view/View;Landroid/view/KeyEvent;)Z"

/** The reason Messenger gives for closing a chat head when it answers the back key. */
internal const val CHAT_HEAD_BACK_REASON = "back_button"

private fun Method.isOverridable() = !AccessFlags.STATIC.isSet(accessFlags) && implementation != null

/** What stops the hooks from going into [view], or null when it has the tested shape. */
internal fun chatHeadBackProblem(view: ClassDef?, classOf: (String) -> ClassDef?): String? {
    if (view == null) return "no chat head window view"
    val methods = view.methods.associateBy { it.hookId() }
    val keys = methods[CHAT_HEAD_KEYS]?.takeIf { it.isOverridable() } ?: return "the chat head window doesn't take keys itself"
    if (keys.implementation!!.registerCount <= 2) return "no local register in $CHAT_HEAD_KEYS"
    val answersBack = methods[CHAT_HEAD_KEY_UP]?.takeIf { it.isOverridable() }?.implementation?.instructions?.any {
        ((it as? ReferenceInstruction)?.reference as? StringReference)?.string == CHAT_HEAD_BACK_REASON
    } == true
    if (!answersBack) return "the chat head window doesn't answer the back key"
    if (CHAT_HEAD_TOUCHES in methods) return "the chat head window already takes touches itself"
    // The added method calls up to ViewGroup's, through any override Messenger has on the way, but can't override a final one.
    var parent = view.superclass
    while (parent != VIEW_GROUP) {
        val at = parent?.let(classOf) ?: return "the chat head window isn't a ViewGroup"
        if (at.methods.any { it.hookId() == "${at.type}->$CHAT_HEAD_TOUCH" && AccessFlags.FINAL.isSet(it.accessFlags) }) {
            return "${at.type} doesn't let the chat head window take touches"
        }
        parent = at.superclass
    }
    return null
}

/** ViewGroup's own touch dispatch, unless the extension keeps the touch. p0 is v1 and p1 is v2. */
internal fun chatHeadTouchMethod(): MutableMethod = MutableMethod(ImmutableMethod(
    CHAT_HEADS_FULL_VIEW, "dispatchTouchEvent", listOf(ImmutableMethodParameter(MOTION_EVENT, null, null)), "Z",
    AccessFlags.PUBLIC.value, null, null, ImmutableMethodImplementation(3, emptyList(), null, null),
)).apply {
    addInstructionsWithLabels(0, """
        invoke-static {p0, p1}, $CHAT_HEAD_TOUCH_CALL
        move-result v0
        if-nez v0, :kept
        invoke-super {p0, p1}, $VIEW_GROUP->$CHAT_HEAD_TOUCH
        move-result v0
        :kept
        return v0
    """.trimIndent())
}

internal fun MutableClass.injectChatHeadBack() {
    methods.single { it.hookId() == CHAT_HEAD_KEYS }.apply {
        addInstructionsWithLabels(0, """
            invoke-static/range {p0 .. p1}, $CHAT_HEAD_KEY_CALL
            move-result v0
            if-eqz v0, :stock_keys
            return v0
        """.trimIndent(), ExternalLabel("stock_keys", getInstruction(0)))
    }
    methods.add(chatHeadTouchMethod())
}

@Suppress("unused")
val chatHeadBackPatch = patch(
    name = "Swipe back in chat heads",
    description = "Lets the back swipe work in an open chat head on phones that keep it for their home screen, like Xiaomi phones with HyperOS. Swiping in from the left or right edge shows a back arrow, and letting go goes back in the chat or closes the keyboard. Where the phone already goes back by itself, and with button navigation, nothing changes.",
    default = true,
) {
    category("Fixes")
    compatibleWith(MessengerTarget.COMPATIBILITY)
    dependsOn(settingsExtension)
    execute {
        chatHeadBackProblem(classDefByOrNull(CHAT_HEADS_FULL_VIEW)) { classDefByOrNull(it) }?.let {
            throw PatchException("Messenger controls: $it. Use an unmodified Messenger ${MessengerTarget.supportedApks()}.")
        }
        mutableClassDefBy(CHAT_HEADS_FULL_VIEW).injectChatHeadBack()
    }
}
