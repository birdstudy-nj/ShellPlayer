package com.mytv.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView

object UiKit {
    val BG_ROOT = Color.parseColor("#0F1115")
    val BG_SURFACE = Color.parseColor("#161A22")
    val BG_CARD = Color.parseColor("#1B1F27")
    val BORDER_NORMAL = Color.parseColor("#2A303C")
    val ACCENT_BLUE = Color.parseColor("#2979FF")
    val ACCENT_GREEN = Color.parseColor("#2E7D32")
    val ACCENT_ORANGE = Color.parseColor("#FB8C00")
    val ACCENT_WARN = Color.parseColor("#FF7043")
    val TEXT_PRIMARY = Color.parseColor("#F5F7FA")
    val TEXT_SECONDARY = Color.parseColor("#9AA4B2")
    val TEXT_MUTED = Color.parseColor("#6B7280")

    fun dp(context: Context, value: Int): Int {
        return (value * context.resources.displayMetrics.density).toInt()
    }

    fun darkDialogTheme(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            android.R.style.Theme_DeviceDefault_Dialog_Alert
        } else {
            android.R.style.Theme_DeviceDefault_Dialog
        }
    }

    fun dialogTitleView(context: Context, title: String): View {
        val bar = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(Color.TRANSPARENT)
        }
        bar.addView(TextView(context).apply {
            text = title
            textSize = 19f
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(TEXT_PRIMARY)
            setPadding(dp(context, 22), dp(context, 15), dp(context, 22), dp(context, 15))
        })
        bar.addView(View(context).apply {
            setBackgroundColor(BORDER_NORMAL)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                dp(context, 1).coerceAtLeast(1)
            )
        })
        return bar
    }

    fun showDarkDialog(dialog: android.app.AlertDialog) {
        dialog.show()
        try {
            val ctx = dialog.context
            dialog.window?.setBackgroundDrawable(
                android.graphics.drawable.InsetDrawable(
                    roundedBg(ctx, BG_SURFACE, 10, BORDER_NORMAL, 1),
                    dp(ctx, 16)
                )
            )
            val res = ctx.resources
            listOf("parentPanel", "topPanel", "contentPanel", "customPanel").forEach { name ->
                val id = res.getIdentifier(name, "id", "android")
                if (id != 0) {
                    dialog.findViewById<View>(id)?.setBackgroundColor(Color.TRANSPARENT)
                }
            }
            listOf("titleDivider", "titleDividerTop", "titleDividerNoCustom", "spacer").forEach { name ->
                val id = res.getIdentifier(name, "id", "android")
                if (id != 0) {
                    dialog.findViewById<View>(id)?.visibility = View.GONE
                }
            }
            val bpId = res.getIdentifier("buttonPanel", "id", "android")
            if (bpId != 0) {
                val bp = dialog.findViewById<View>(bpId)
                if (bp != null) {
                    val hasBtn = listOf(
                        android.content.DialogInterface.BUTTON_POSITIVE,
                        android.content.DialogInterface.BUTTON_NEGATIVE,
                        android.content.DialogInterface.BUTTON_NEUTRAL
                    ).any { which ->
                        val b = dialog.getButton(which)
                        b != null && b.visibility == View.VISIBLE
                    }
                    if (!hasBtn) {
                        bp.visibility = View.GONE
                    } else {
                        bp.setBackgroundColor(BG_SURFACE)
                    }
                }
            }
        } catch (_: Exception) {
        }
    }
    
    fun roundedBg(
        context: Context,
        fillColor: Int,
        radiusDp: Int = 8,
        strokeColor: Int = Color.TRANSPARENT,
        strokeWidthDp: Int = 0
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, radiusDp).toFloat()
            setColor(fillColor)
            if (strokeWidthDp > 0 && strokeColor != Color.TRANSPARENT) {
                setStroke(dp(context, strokeWidthDp), strokeColor)
            }
        }
    }

    fun focusableCardBg(context: Context, radiusDp: Int = 10): StateListDrawable {
        val focused = roundedBg(context, Color.parseColor("#232C3D"), radiusDp, ACCENT_BLUE, 2)
        val pressed = roundedBg(context, Color.parseColor("#1F2A3C"), radiusDp, ACCENT_BLUE, 2)
        val normal = roundedBg(context, BG_CARD, radiusDp, BORDER_NORMAL, 1)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_selected), focused)
            addState(intArrayOf(), normal)
        }
    }

    fun segmentedOptionBg(context: Context, selected: Boolean): StateListDrawable {
        val normalFill = if (selected) Color.parseColor("#1D3557") else BG_CARD
        val normalBorder = if (selected) ACCENT_BLUE else BORDER_NORMAL
        val normalStroke = if (selected) 2 else 1
        val focusedFill = if (selected) Color.parseColor("#254A7C") else Color.parseColor("#232C3D")
        val focused = roundedBg(context, focusedFill, 7, Color.parseColor("#64B5F6"), 2)
        val normal = roundedBg(context, normalFill, 7, normalBorder, normalStroke)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    fun listSelectorBg(context: Context): StateListDrawable {
        val active = roundedBg(context, Color.parseColor("#253247"), 8, ACCENT_BLUE, 2)
        val idle = roundedBg(context, Color.TRANSPARENT, 8)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), active)
            addState(intArrayOf(android.R.attr.state_focused), active)
            addState(intArrayOf(android.R.attr.state_selected), active)
            addState(intArrayOf(), idle)
        }
    }

    fun tvButton(
        context: Context,
        label: String,
        normalColor: Int = BG_CARD,
        onClick: () -> Unit
    ): Button {
        val focused = roundedBg(context, ACCENT_BLUE, 7, Color.WHITE, 2)
        val normal = roundedBg(context, normalColor, 7, BORDER_NORMAL, 1)
        val bg = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
        return Button(context).apply {
            text = label
            textSize = 15f
            isAllCaps = false
            isFocusable = true
            setTextColor(TEXT_PRIMARY)
            background = bg
            setPadding(dp(context, 16), dp(context, 9), dp(context, 16), dp(context, 9))
            minHeight = 0
            minimumHeight = 0
            setOnClickListener { onClick() }
        }
    }

    fun darkEditText(context: Context, hintText: String, initial: String = ""): EditText {
        val focused = roundedBg(context, Color.parseColor("#11151E"), 6, ACCENT_BLUE, 2)
        val normal = roundedBg(context, Color.parseColor("#11151E"), 6, BORDER_NORMAL, 1)
        val bg = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
        return EditText(context).apply {
            hint = hintText
            setText(initial)
            setTextColor(TEXT_PRIMARY)
            setHintTextColor(TEXT_MUTED)
            textSize = 15f
            isSingleLine = true
            background = bg
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        }
    }

    fun fieldLabel(context: Context, text: String): TextView {
        return TextView(context).apply {
            this.text = text
            textSize = 13f
            setTextColor(TEXT_SECONDARY)
            setPadding(0, dp(context, 10), 0, dp(context, 4))
        }
    }

    fun attachScaleFocus(view: View) {
        view.setOnFocusChangeListener { v, hasFocus ->
            val target = if (hasFocus) 1.03f else 1.0f
            v.animate().scaleX(target).scaleY(target).setDuration(110).start()
        }
    }

    fun createThreeColorSeekDrawable(context: Context): Drawable {
        val bg = roundedBg(context, Color.parseColor("#445060"), 4)
        val sec = ClipDrawable(roundedBg(context, Color.parseColor("#90A4AE"), 4), Gravity.START, ClipDrawable.HORIZONTAL)
        val prog = ClipDrawable(roundedBg(context, ACCENT_BLUE, 4), Gravity.START, ClipDrawable.HORIZONTAL)
        return LayerDrawable(arrayOf(bg, sec, prog)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.secondaryProgress)
            setId(2, android.R.id.progress)
        }
    }

    // ==================== Canvas 自绘矢量图标（零字库依赖，兼容 Android 4.4.2+） ====================

    fun createFolderIcon(context: Context, sizeDp: Int = 22): Drawable {
        val px = dp(context, sizeDp).coerceAtLeast(16)
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val w = px.toFloat()
        val h = px.toFloat()

        p.color = Color.parseColor("#D49B2A")
        val tab = RectF(w * 0.08f, h * 0.16f, w * 0.48f, h * 0.42f)
        c.drawRoundRect(tab, w * 0.09f, h * 0.09f, p)

        p.color = Color.parseColor("#F5B841")
        val body = RectF(w * 0.08f, h * 0.28f, w * 0.92f, h * 0.84f)
        c.drawRoundRect(body, w * 0.12f, h * 0.12f, p)
        return BitmapDrawable(context.resources, bmp)
    }

    fun createVideoIcon(context: Context, sizeDp: Int = 22): Drawable {
        val px = dp(context, sizeDp).coerceAtLeast(16)
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val w = px.toFloat()
        val h = px.toFloat()

        p.color = Color.parseColor("#2979FF")
        val body = RectF(w * 0.08f, h * 0.16f, w * 0.92f, h * 0.84f)
        c.drawRoundRect(body, w * 0.14f, h * 0.14f, p)

        p.color = Color.WHITE
        val tri = Path().apply {
            moveTo(w * 0.40f, h * 0.34f)
            lineTo(w * 0.40f, h * 0.66f)
            lineTo(w * 0.68f, h * 0.50f)
            close()
        }
        c.drawPath(tri, p)
        return BitmapDrawable(context.resources, bmp)
    }

    fun createBackIcon(context: Context, sizeDp: Int = 22): Drawable {
        val px = dp(context, sizeDp).coerceAtLeast(16)
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#9AA4B2")
            style = Paint.Style.STROKE
            strokeWidth = px * 0.11f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val w = px.toFloat()
        val h = px.toFloat()
        val path = Path().apply {
            moveTo(w * 0.42f, h * 0.25f)
            lineTo(w * 0.18f, h * 0.50f)
            lineTo(w * 0.42f, h * 0.75f)
            moveTo(w * 0.22f, h * 0.50f)
            lineTo(w * 0.82f, h * 0.50f)
        }
        c.drawPath(path, p)
        return BitmapDrawable(context.resources, bmp)
    }

    fun createArrowLeftIcon(context: Context, sizeDp: Int = 14, color: Int = ACCENT_BLUE): Drawable {
        val px = dp(context, sizeDp).coerceAtLeast(12)
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        val w = px.toFloat()
        val h = px.toFloat()
        val path = Path().apply {
            moveTo(w * 0.76f, h * 0.16f)
            lineTo(w * 0.20f, h * 0.50f)
            lineTo(w * 0.76f, h * 0.84f)
            close()
        }
        c.drawPath(path, p)
        return BitmapDrawable(context.resources, bmp)
    }

    fun createArrowRightIcon(context: Context, sizeDp: Int = 14, color: Int = ACCENT_BLUE): Drawable {
        val px = dp(context, sizeDp).coerceAtLeast(12)
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        val w = px.toFloat()
        val h = px.toFloat()
        val path = Path().apply {
            moveTo(w * 0.24f, h * 0.16f)
            lineTo(w * 0.80f, h * 0.50f)
            lineTo(w * 0.24f, h * 0.84f)
            close()
        }
        c.drawPath(path, p)
        return BitmapDrawable(context.resources, bmp)
    }

    fun createArrowDownIcon(context: Context, sizeDp: Int = 12, color: Int = TEXT_SECONDARY): Drawable {
        val px = dp(context, sizeDp).coerceAtLeast(10)
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        val w = px.toFloat()
        val h = px.toFloat()
        val path = Path().apply {
            moveTo(w * 0.16f, h * 0.28f)
            lineTo(w * 0.84f, h * 0.28f)
            lineTo(w * 0.50f, h * 0.76f)
            close()
        }
        c.drawPath(path, p)
        return BitmapDrawable(context.resources, bmp)
    }

    fun createCheckIcon(context: Context, sizeDp: Int = 15, color: Int = Color.parseColor("#80D8FF")): Drawable {
        val px = dp(context, sizeDp).coerceAtLeast(12)
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = px * 0.14f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val w = px.toFloat()
        val h = px.toFloat()
        val path = Path().apply {
            moveTo(w * 0.18f, h * 0.52f)
            lineTo(w * 0.42f, h * 0.76f)
            lineTo(w * 0.84f, h * 0.26f)
        }
        c.drawPath(path, p)
        return BitmapDrawable(context.resources, bmp)
    }

    fun createCrossIcon(context: Context, sizeDp: Int = 14, color: Int = TEXT_MUTED): Drawable {
        val px = dp(context, sizeDp).coerceAtLeast(12)
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = px * 0.13f
            strokeCap = Paint.Cap.ROUND
        }
        val w = px.toFloat()
        val h = px.toFloat()
        c.drawLine(w * 0.24f, h * 0.24f, w * 0.76f, h * 0.76f, p)
        c.drawLine(w * 0.76f, h * 0.24f, w * 0.24f, h * 0.76f, p)
        return BitmapDrawable(context.resources, bmp)
    }

    fun createPlayIcon(context: Context, sizeDp: Int = 14, color: Int = Color.parseColor("#80D8FF")): Drawable {
        return createArrowRightIcon(context, sizeDp, color)
    }
}
