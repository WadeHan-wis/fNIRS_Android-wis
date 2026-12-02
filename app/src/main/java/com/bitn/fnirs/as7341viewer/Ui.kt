package com.bitn.fnirs.as7341viewer

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/** 블랙 + 블루 톤 색상 (모든 화면 요소가 여기 값만 쓴다) */
object Palette {
    val BG = Color.rgb(8, 10, 15)
    val SURFACE = Color.rgb(17, 21, 30)
    val SURFACE_2 = Color.rgb(25, 31, 44)
    val BORDER = Color.rgb(36, 45, 64)
    val TEXT = Color.rgb(230, 235, 245)
    val TEXT_DIM = Color.rgb(138, 150, 172)
    val PRIMARY = Color.rgb(47, 128, 255)
    val PRIMARY_PRESSED = Color.rgb(30, 96, 210)
    val PRIMARY_SOFT = Color.rgb(20, 44, 88)
    val ACCENT = Color.rgb(90, 200, 250)
    val OK = Color.rgb(64, 200, 140)
    val WARN = Color.rgb(240, 180, 70)
    val ERR = Color.rgb(240, 90, 90)
    val REC = Color.rgb(235, 70, 80)
    val SERIES = intArrayOf(Color.rgb(90, 160, 255), Color.rgb(90, 220, 250), Color.rgb(160, 130, 255), Color.rgb(240, 180, 70))
}

class Ui(private val ctx: Context) {
    fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()
    fun dpf(v: Int): Float = v * ctx.resources.displayMetrics.density

    fun rounded(fill: Int, radiusDp: Int = 12, stroke: Int? = null): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dpf(radiusDp)
        if (stroke != null) setStroke(dp(1), stroke)
    }

    fun text(value: String = "", size: Float = 14f, color: Int = Palette.TEXT, bold: Boolean = false): TextView =
        TextView(ctx).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }

    fun label(value: String): TextView = text(value.uppercase(), 11f, Palette.TEXT_DIM, bold = true).apply { letterSpacing = 0.08f }

    enum class Kind { PRIMARY, SECONDARY, GHOST, DANGER }

    fun button(value: String, kind: Kind = Kind.PRIMARY, onClick: (View) -> Unit = {}): Button = Button(ctx).apply {
        text = value
        isAllCaps = false
        textSize = 15f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        stateListAnimator = null
        minHeight = dp(48)
        setPadding(dp(16), 0, dp(16), 0)
        style(this, kind)
        setOnClickListener(onClick)
    }

    fun style(b: Button, kind: Kind) {
        if (b.tag == kind) return       // 1초마다 갱신돼도 같은 스타일이면 drawable 을 새로 만들지 않는다
        b.tag = kind
        val (fill, stroke, fg) = when (kind) {
            Kind.PRIMARY -> Triple(Palette.PRIMARY, null, Color.WHITE)
            Kind.SECONDARY -> Triple(Palette.SURFACE_2, Palette.BORDER, Palette.TEXT)
            Kind.GHOST -> Triple(Color.TRANSPARENT, Palette.BORDER, Palette.ACCENT)
            Kind.DANGER -> Triple(Palette.REC, null, Color.WHITE)
        }
        b.background = RippleDrawable(ColorStateList.valueOf(Color.argb(60, 255, 255, 255)), rounded(fill, 10, stroke), null)
        b.setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(Palette.TEXT_DIM, fg)))
    }

    /** 선택형 칩(프리셋 등). selected 상태는 setChip()으로 바꾼다. */
    fun chip(value: String, onClick: (View) -> Unit): Button = Button(ctx).apply {
        text = value
        isAllCaps = false
        textSize = 13f
        stateListAnimator = null
        minHeight = dp(40)
        minimumHeight = dp(40)
        setPadding(dp(12), 0, dp(12), 0)
        setChip(this, false)
        setOnClickListener(onClick)
    }

    fun setChip(b: Button, selected: Boolean) {
        if (b.tag == selected) return
        b.tag = selected
        b.background = RippleDrawable(
            ColorStateList.valueOf(Color.argb(60, 255, 255, 255)),
            rounded(if (selected) Palette.PRIMARY_SOFT else Palette.SURFACE_2, 20, if (selected) Palette.PRIMARY else Palette.BORDER), null,
        )
        b.setTextColor(if (selected) Palette.TEXT else Palette.TEXT_DIM)
    }

    fun card(): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(Palette.SURFACE, 16, Palette.BORDER)
        setPadding(dp(18), dp(16), dp(18), dp(18))
    }

    /** 카드 머리: 단계 번호 + 제목 + 오른쪽 상태 텍스트 */
    fun cardHeader(step: String?, title: String, right: View? = null): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        if (step != null) {
            addView(text(step, 12f, Palette.PRIMARY, bold = true).apply {
                gravity = Gravity.CENTER
                background = rounded(Palette.PRIMARY_SOFT, 12)
            }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(10) })
        }
        addView(text(title, 17f, Palette.TEXT, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        if (right != null) addView(right)
    }

    fun input(hint: String, numeric: Boolean = false): EditText = EditText(ctx).apply {
        this.hint = hint
        setHintTextColor(Palette.TEXT_DIM)
        setTextColor(Palette.TEXT)
        textSize = 15f
        setSingleLine(true)
        background = rounded(Palette.SURFACE_2, 10, Palette.BORDER)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        if (numeric) {
            inputType = InputType.TYPE_CLASS_NUMBER
            gravity = Gravity.CENTER
        }
    }

    /** 상태 점 + 글자 (연결 상태 표시용) */
    fun pill(): TextView = text("", 13f, Palette.TEXT, bold = true).apply {
        setPadding(dp(12), dp(6), dp(12), dp(6))
        background = rounded(Palette.SURFACE_2, 20, Palette.BORDER)
    }

    fun setPill(t: TextView, value: String, color: Int) {
        t.text = "●  $value"
        t.setTextColor(color)
        t.background = rounded(Palette.SURFACE_2, 20, color and 0x00FFFFFF or (0x80 shl 24))
    }

    fun divider(): View = View(ctx).apply { setBackgroundColor(Palette.BORDER) }

    fun lp(w: Int = -1, h: Int = -2, weight: Float = 0f, top: Int = 0, bottom: Int = 0, start: Int = 0, end: Int = 0) =
        LinearLayout.LayoutParams(w, h, weight).apply { setMargins(dp(start), dp(top), dp(end), dp(bottom)) }

    fun row(gravity: Int = Gravity.CENTER_VERTICAL): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        this.gravity = gravity
    }

    fun column(): LinearLayout = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
}
