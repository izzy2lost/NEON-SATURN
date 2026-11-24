package com.izzy2lost.neonsaturn

import android.content.Context
import android.view.InputDevice
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.Window
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.annotation.StyleRes
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * Which controller input drives each Saturn button. Inputs are Android key codes; analog triggers count as
 * [KeyEvent.KEYCODE_BUTTON_L2]/[KeyEvent.KEYCODE_BUTTON_R2] and hats as the D-pad keys, so a binding works the same
 * whether the controller reports them as keys or axes. 0 means unbound. The left stick always steers.
 */
class ControllerMapping(private val keyCodes: IntArray = DEFAULT_KEY_CODES.copyOf()) {
    init {
        require(keyCodes.size == TARGETS.size)
    }

    fun keyCodeFor(targetIndex: Int): Int = keyCodes[targetIndex]

    /** Binds [keyCode] to the target, handing the target's old input to whichever target had [keyCode]. */
    fun bind(targetIndex: Int, keyCode: Int) {
        val previous = keyCodes[targetIndex]
        val other = keyCodes.indexOf(keyCode)
        if (other >= 0 && other != targetIndex) {
            keyCodes[other] = previous
        }
        keyCodes[targetIndex] = keyCode
    }

    fun clear(targetIndex: Int) {
        keyCodes[targetIndex] = 0
    }

    /** Saturn buttons ([Target.bit] mask) held while exactly [pressed] key codes are down. */
    fun buttonMask(pressed: Set<Int>): Int {
        var mask = 0
        for (index in TARGETS.indices) {
            val keyCode = keyCodes[index]
            if (keyCode != 0 && keyCode in pressed) {
                mask = mask or TARGETS[index].bit
            }
        }
        return mask
    }

    fun encode(): String = keyCodes.joinToString(",")

    data class Target(@StringRes val label: Int, val bit: Int)

    companion object {
        // Bits match kTouchButton*/kPadButton* in emulator_main.cpp.
        val TARGETS = listOf(
            Target(R.string.saturn_button_a, 1 shl 0),
            Target(R.string.saturn_button_b, 1 shl 1),
            Target(R.string.saturn_button_c, 1 shl 2),
            Target(R.string.saturn_button_x, 1 shl 3),
            Target(R.string.saturn_button_y, 1 shl 4),
            Target(R.string.saturn_button_z, 1 shl 5),
            Target(R.string.saturn_button_l, 1 shl 6),
            Target(R.string.saturn_button_r, 1 shl 7),
            Target(R.string.saturn_button_start, 1 shl 8),
            Target(R.string.saturn_button_up, 1 shl 9),
            Target(R.string.saturn_button_down, 1 shl 10),
            Target(R.string.saturn_button_left, 1 shl 11),
            Target(R.string.saturn_button_right, 1 shl 12),
        )

        /** The layout the app shipped with before remapping existed: triggers on C and Z. */
        private val DEFAULT_KEY_CODES = intArrayOf(
            KeyEvent.KEYCODE_BUTTON_A,
            KeyEvent.KEYCODE_BUTTON_B,
            KeyEvent.KEYCODE_BUTTON_L2,
            KeyEvent.KEYCODE_BUTTON_X,
            KeyEvent.KEYCODE_BUTTON_Y,
            KeyEvent.KEYCODE_BUTTON_R2,
            KeyEvent.KEYCODE_BUTTON_L1,
            KeyEvent.KEYCODE_BUTTON_R1,
            KeyEvent.KEYCODE_BUTTON_START,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
        )

        fun decode(encoded: String?): ControllerMapping {
            val values = encoded?.split(',')?.mapNotNull { it.trim().toIntOrNull() }
            return if (values != null && values.size == TARGETS.size) {
                ControllerMapping(values.toIntArray())
            } else {
                ControllerMapping()
            }
        }

        private fun isDpadKey(keyCode: Int): Boolean =
            keyCode == KeyEvent.KEYCODE_DPAD_UP ||
                keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT

        /**
         * Key events that belong to a game controller. Keyboard arrows are left alone (the emulator has its own
         * keyboard layout), but controllers that report their D-pad as arrow keys still count.
         */
        fun isControllerKey(event: KeyEvent): Boolean {
            if (KeyEvent.isGamepadButton(event.keyCode)) {
                return true
            }
            if (!isDpadKey(event.keyCode)) {
                return false
            }
            val sources = event.device?.sources ?: event.source
            return sources and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
                sources and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK
        }

        /** Select opens the in-game menu and Mode (home) belongs to the system, so neither can be bound. */
        fun isBindable(keyCode: Int): Boolean =
            keyCode != KeyEvent.KEYCODE_BUTTON_SELECT && keyCode != KeyEvent.KEYCODE_BUTTON_MODE

        fun isJoystickMotion(event: MotionEvent): Boolean =
            event.isFromSource(InputDevice.SOURCE_JOYSTICK) && event.actionMasked == MotionEvent.ACTION_MOVE

        fun keyLabel(context: Context, keyCode: Int): String =
            when (keyCode) {
                0 -> context.getString(R.string.controller_mapping_unbound)
                KeyEvent.KEYCODE_BUTTON_A -> "A"
                KeyEvent.KEYCODE_BUTTON_B -> "B"
                KeyEvent.KEYCODE_BUTTON_C -> "C"
                KeyEvent.KEYCODE_BUTTON_X -> "X"
                KeyEvent.KEYCODE_BUTTON_Y -> "Y"
                KeyEvent.KEYCODE_BUTTON_Z -> "Z"
                KeyEvent.KEYCODE_BUTTON_L1 -> "L1"
                KeyEvent.KEYCODE_BUTTON_R1 -> "R1"
                KeyEvent.KEYCODE_BUTTON_L2 -> "L2"
                KeyEvent.KEYCODE_BUTTON_R2 -> "R2"
                KeyEvent.KEYCODE_BUTTON_THUMBL -> "L3"
                KeyEvent.KEYCODE_BUTTON_THUMBR -> "R3"
                KeyEvent.KEYCODE_BUTTON_START -> "Start"
                KeyEvent.KEYCODE_DPAD_UP -> context.getString(R.string.controller_dpad_up)
                KeyEvent.KEYCODE_DPAD_DOWN -> context.getString(R.string.controller_dpad_down)
                KeyEvent.KEYCODE_DPAD_LEFT -> context.getString(R.string.controller_dpad_left)
                KeyEvent.KEYCODE_DPAD_RIGHT -> context.getString(R.string.controller_dpad_right)
                else -> KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_").replace('_', ' ')
            }
    }
}

/**
 * Turns controller key and joystick events into Saturn buttons through a [ControllerMapping] and reports every
 * change. Triggers and hats are folded into key codes (see [ControllerMapping]), so they can be bound like buttons.
 */
class GamepadInputTracker(
    var mapping: ControllerMapping,
    private val onChanged: (buttonMask: Int, stickX: Float, stickY: Float) -> Unit,
) {
    private val heldKeys = HashSet<Int>()
    private val axisKeys = HashSet<Int>()
    private var stickX = 0f
    private var stickY = 0f
    private var lastMask = 0
    private var lastStickX = 0f
    private var lastStickY = 0f

    /** Returns true when the event was a controller button this tracker consumed. */
    fun onKeyEvent(event: KeyEvent): Boolean {
        if (!ControllerMapping.isControllerKey(event) || event.keyCode == KeyEvent.KEYCODE_BUTTON_MODE) {
            return false
        }
        when (event.action) {
            KeyEvent.ACTION_DOWN -> heldKeys += event.keyCode
            KeyEvent.ACTION_UP -> heldKeys -= event.keyCode
        }
        publish(force = false)
        return true
    }

    fun onMotionEvent(event: MotionEvent): Boolean {
        if (!ControllerMapping.isJoystickMotion(event)) {
            return false
        }
        stickX = event.getAxisValue(MotionEvent.AXIS_X)
        stickY = event.getAxisValue(MotionEvent.AXIS_Y)
        foldAxesIntoKeys(event, axisKeys)
        publish(force = false)
        return true
    }

    /** Forget everything held, e.g. while a menu has the controller's events. */
    fun reset() {
        heldKeys.clear()
        axisKeys.clear()
        stickX = 0f
        stickY = 0f
        publish(force = true)
    }

    /** Re-applies the current inputs, e.g. after the mapping changed. */
    fun refresh() = publish(force = true)

    private fun publish(force: Boolean) {
        val mask = mapping.buttonMask(heldKeys + axisKeys)
        if (!force && mask == lastMask && stickX == lastStickX && stickY == lastStickY) {
            return
        }
        lastMask = mask
        lastStickX = stickX
        lastStickY = stickY
        onChanged(mask, stickX, stickY)
    }

    companion object {
        private const val TRIGGER_PRESS = 0.5f
        private const val TRIGGER_RELEASE = 0.35f
        private const val HAT_THRESHOLD = 0.5f

        /** Updates [keys] with the triggers and hat of [event], with a little hysteresis on the triggers. */
        fun foldAxesIntoKeys(event: MotionEvent, keys: MutableSet<Int>) {
            val left = maxOf(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE))
            val right = maxOf(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS))
            updateTrigger(keys, KeyEvent.KEYCODE_BUTTON_L2, left)
            updateTrigger(keys, KeyEvent.KEYCODE_BUTTON_R2, right)

            val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
            val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
            setKey(keys, KeyEvent.KEYCODE_DPAD_LEFT, hatX <= -HAT_THRESHOLD)
            setKey(keys, KeyEvent.KEYCODE_DPAD_RIGHT, hatX >= HAT_THRESHOLD)
            setKey(keys, KeyEvent.KEYCODE_DPAD_UP, hatY <= -HAT_THRESHOLD)
            setKey(keys, KeyEvent.KEYCODE_DPAD_DOWN, hatY >= HAT_THRESHOLD)
        }

        private fun updateTrigger(keys: MutableSet<Int>, keyCode: Int, value: Float) {
            val held = keyCode in keys
            setKey(keys, keyCode, if (held) value > TRIGGER_RELEASE else value >= TRIGGER_PRESS)
        }

        private fun setKey(keys: MutableSet<Int>, keyCode: Int, pressed: Boolean) {
            if (pressed) keys += keyCode else keys -= keyCode
        }
    }
}

/** Lists each Saturn button with its controller input; picking one waits for the controller button to use. */
object ControllerMappingDialog {
    /**
     * [themedContext] styles the dialogs, [dialogTheme] is the MaterialAlertDialog overlay. [onDismiss] runs once the
     * list closes; the mapping is saved as it changes.
     */
    fun show(
        themedContext: Context,
        @StyleRes dialogTheme: Int,
        store: BootstrapStore,
        onDismiss: () -> Unit = {},
    ): AlertDialog {
        val mapping = store.loadControllerMapping()
        val inflater = LayoutInflater.from(themedContext)
        val content = inflater.inflate(R.layout.dialog_controller_mapping, null, false)
        val list = content.findViewById<LinearLayout>(R.id.controllerMappingList)
        content.findViewById<MaterialSwitch>(R.id.analogPadSwitch).apply {
            isChecked = store.loadAnalogPadEnabled()
            setOnCheckedChangeListener { _, isChecked -> store.saveAnalogPadEnabled(isChecked) }
        }
        var captureDialog: AlertDialog? = null

        val bindingViews = ControllerMapping.TARGETS.map { target ->
            val row = inflater.inflate(R.layout.item_controller_mapping, list, false)
            row.findViewById<TextView>(R.id.controllerMappingTarget).setText(target.label)
            list.addView(row)
            row to row.findViewById<TextView>(R.id.controllerMappingBinding)
        }

        fun refreshRows() {
            bindingViews.forEachIndexed { index, (_, binding) ->
                binding.text = ControllerMapping.keyLabel(themedContext, mapping.keyCodeFor(index))
            }
        }

        fun commit() {
            store.saveControllerMapping(mapping)
            refreshRows()
        }

        bindingViews.forEachIndexed { index, (row, _) ->
            row.setOnClickListener {
                if (captureDialog?.isShowing == true) {
                    return@setOnClickListener
                }
                captureDialog = showCaptureDialog(
                    themedContext,
                    dialogTheme,
                    ControllerMapping.TARGETS[index].label,
                    onCaptured = { keyCode ->
                        mapping.bind(index, keyCode)
                        commit()
                    },
                    onCleared = {
                        mapping.clear(index)
                        commit()
                    },
                ).also { it.setOnDismissListener { captureDialog = null } }
            }
        }
        refreshRows()

        val dialog = MaterialAlertDialogBuilder(themedContext, dialogTheme)
            .setTitle(R.string.controller_mapping_title)
            .setView(content)
            .setPositiveButton(R.string.controller_mapping_done, null)
            .setNeutralButton(R.string.controller_mapping_reset, null)
            .create()
        dialog.setOnShowListener {
            // Reset keeps the dialog open so the new layout is visible.
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                ControllerMapping().let { defaults ->
                    ControllerMapping.TARGETS.indices.forEach { mapping.bind(it, defaults.keyCodeFor(it)) }
                }
                commit()
            }
            bindingViews.firstOrNull()?.first?.requestFocus()
        }
        dialog.setOnDismissListener {
            captureDialog?.dismiss()
            onDismiss()
        }
        dialog.show()
        return dialog
    }

    private fun showCaptureDialog(
        context: Context,
        @StyleRes dialogTheme: Int,
        @StringRes targetLabel: Int,
        onCaptured: (Int) -> Unit,
        onCleared: () -> Unit,
    ): AlertDialog {
        val dialog = MaterialAlertDialogBuilder(context, dialogTheme)
            .setTitle(context.getString(R.string.controller_mapping_capture_title, context.getString(targetLabel)))
            .setMessage(R.string.controller_mapping_capture_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.controller_mapping_clear) { _, _ -> onCleared() }
            .create()

        var captured = false
        fun capture(keyCode: Int) {
            if (captured) return
            captured = true
            onCaptured(keyCode)
            dialog.dismiss()
        }

        // A Material dialog can't be subclassed, so its window callback is wrapped instead: joystick motion (analog
        // triggers, hats) never reaches a key listener.
        dialog.setOnShowListener {
            val window = dialog.window ?: return@setOnShowListener
            val original = window.callback
            window.callback = object : Window.Callback by original {
                private val axisKeys = HashSet<Int>()

                override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                    if (ControllerMapping.isControllerKey(event)) {
                        if (event.keyCode == KeyEvent.KEYCODE_BUTTON_SELECT) {
                            if (event.action == KeyEvent.ACTION_UP) dialog.cancel()
                            return true
                        }
                        if (ControllerMapping.isBindable(event.keyCode)) {
                            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                                capture(event.keyCode)
                            }
                            return true
                        }
                    }
                    return original.dispatchKeyEvent(event)
                }

                override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
                    if (ControllerMapping.isJoystickMotion(event)) {
                        val before = HashSet(axisKeys)
                        GamepadInputTracker.foldAxesIntoKeys(event, axisKeys)
                        (axisKeys - before).firstOrNull()?.let(::capture)
                        return true
                    }
                    return original.dispatchGenericMotionEvent(event)
                }
            }
        }
        dialog.show()
        return dialog
    }
}
