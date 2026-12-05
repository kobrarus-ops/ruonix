package ru.kost.ruvoice

import android.content.Context
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.radiobutton.MaterialRadioButton

/**
 * Списки в диалогах своим View.
 *
 * MaterialAlertDialogBuilder списки НЕ показывает: `setItems`, `setSingleChoiceItems` и
 * `setMultiChoiceItems` у него молча не рендерятся — в его разметке (m3_alert_dialog.xml) нет
 * ListView, поэтому диалог открывается с одним заголовком/подсказкой и кнопками. Проверено на
 * Note 8 (Android 9) 30.11.2026: диалог «Какие голоса видят читалки» пришёл без единой галочки.
 * Поэтому строки строим сами: RadioGroup или набор CheckBox в ScrollView.
 */
object Dialogs {
    private const val MAX_HEIGHT_SHARE = 0.55f

    private fun pad(ctx: Context) = (16 * ctx.resources.displayMetrics.density).toInt()

    private fun scroll(ctx: Context, content: View): ScrollView = ScrollView(ctx).apply {
        addView(content)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            (ctx.resources.displayMetrics.heightPixels * MAX_HEIGHT_SHARE).toInt()
        )
    }

    private fun hintView(ctx: Context, text: CharSequence?): TextView? = text?.let {
        TextView(ctx).apply {
            this.text = it
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, (8 * ctx.resources.displayMetrics.density).toInt())
        }
    }

    /** Один выбор. Возвращает View для `setView`; [onPick] зовётся на каждый тап, [selected] — текущий индекс. */
    class Single(val view: View, private val buttons: List<MaterialRadioButton>) {
        var selected: Int = buttons.indexOfFirst { it.isChecked }
            private set
        internal fun bind(index: Int) { selected = index }
    }

    fun singleChoice(
        ctx: Context,
        items: List<CharSequence>,
        checked: Int,
        hint: CharSequence? = null,
        onPick: ((Int) -> Unit)? = null
    ): Single {
        val group = android.widget.RadioGroup(ctx).apply { orientation = LinearLayout.VERTICAL }
        val buttons = items.map { label ->
            MaterialRadioButton(ctx).apply {
                id = View.generateViewId()
                text = label
                isChecked = false
                setPadding(0, 0, 0, 0)
            }.also { group.addView(it) }
        }
        val column = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad(ctx), pad(ctx), pad(ctx), 0)
            hintView(ctx, hint)?.let { addView(it) }
            addView(group)
        }
        val holder = Single(scroll(ctx, column), buttons)
        buttons.getOrNull(checked)?.isChecked = true
        holder.bind(checked.coerceIn(0, (buttons.size - 1).coerceAtLeast(0)))
        group.setOnCheckedChangeListener { _, id ->
            val i = buttons.indexOfFirst { it.id == id }
            if (i >= 0) {
                holder.bind(i)
                onPick?.invoke(i)
            }
        }
        return holder
    }

    /** Несколько выборов. Возвращает View и галочки: `selected` — индексы отмеченных. */
    class Multi(val view: View, val boxes: List<MaterialCheckBox>) {
        fun selected(): List<Int> = boxes.indices.filter { boxes[it].isChecked }
        fun checkedFlags(): BooleanArray = BooleanArray(boxes.size) { boxes[it].isChecked }
    }

    fun multiChoice(
        ctx: Context,
        items: List<CharSequence>,
        checked: BooleanArray,
        hint: CharSequence? = null,
        onToggle: ((Int, Boolean) -> Unit)? = null
    ): Multi {
        val column = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad(ctx), pad(ctx), pad(ctx), 0)
            hintView(ctx, hint)?.let { addView(it) }
        }
        val boxes = items.mapIndexed { i, label ->
            MaterialCheckBox(ctx).apply {
                text = label
                isChecked = checked.getOrElse(i) { true }
                setPadding(0, 0, 0, 0)
            }.also { cb ->
                column.addView(cb)
                if (onToggle != null) cb.setOnCheckedChangeListener { _: CompoundButton, on: Boolean -> onToggle(i, on) }
            }
        }
        return Multi(scroll(ctx, column), boxes)
    }
}
