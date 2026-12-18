package io.github.yigui.fulwin.wristlink.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.yigui.fulwin.wristlink.CloudCar
import io.github.yigui.fulwin.wristlink.R

/**
 * Compact Chery Fulwin emblem badge for OLED auth pages (replaces legacy wireframe car silhouette).
 */
private fun createCheryBrandBadge(context: Context, sizeDp: Float): FrameLayout {
    val sizePx = WatchTheme.dpInt(context, sizeDp)
    val badge = FrameLayout(context).apply {
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFF132C3C.toInt(), 0xFF071118.toInt()),
        ).apply {
            shape = GradientDrawable.OVAL
            setStroke(
                WatchTheme.dpInt(context, 1.1f).coerceAtLeast(1),
                WatchTheme.withAlpha(WatchTheme.ELECTRIC_CYAN, 0.45f),
            )
        }
    }
    val logo = ImageView(context).apply {
        setImageResource(R.drawable.ic_launcher_foreground)
        scaleType = ImageView.ScaleType.FIT_CENTER
        val inset = WatchTheme.dpInt(context, sizeDp * 0.04f)
        setPadding(inset, inset, inset, inset)
    }
    badge.addView(logo, FrameLayout.LayoutParams(sizePx, sizePx, Gravity.CENTER))
    return badge
}

/**
 * Circular OLED brand account entry page (non-blocking; app opens directly to main cockpit).
 */
class StartPageView(context: Context) : ScrollView(context) {
    private val bleBadge: TextView
    private val loginBtn: HoldActionButton
    private val backBtn: HoldActionButton

    var onLoginClick: (() -> Unit)? = null
    var onBackToCockpit: (() -> Unit)? = null

    init {
        setBackgroundColor(WatchTheme.PURE_BLACK)
        isFillViewport = true
        isVerticalScrollBarEnabled = false

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val hPad = WatchTheme.dpInt(context, 24f)
            val vPad = WatchTheme.dpInt(context, 20f)
            setPadding(hPad, vPad, hPad, vPad)
        }

        val brandBadge = createCheryBrandBadge(context, 54f)

        val title = TextView(context).apply {
            text = "风云腕联"
            textSize = 16.5f
            typeface = WatchTheme.boldTypeface
            setTextColor(WatchTheme.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            setPadding(0, WatchTheme.dpInt(context, 6f), 0, 0)
        }

        val brandSub = TextView(context).apply {
            text = "CHERY · FULWIN"
            textSize = 9.5f
            letterSpacing = 0.16f
            typeface = WatchTheme.mediumTypeface
            setTextColor(WatchTheme.withAlpha(WatchTheme.ELECTRIC_CYAN, 0.85f))
            gravity = Gravity.CENTER
            setPadding(0, WatchTheme.dpInt(context, 1f), 0, WatchTheme.dpInt(context, 8f))
        }

        bleBadge = TextView(context).apply {
            textSize = 10f
            typeface = WatchTheme.regularTypeface
            setTextColor(WatchTheme.TEXT_SECONDARY)
            gravity = Gravity.CENTER
            background = WatchTheme.pillDrawable(
                context,
                fillColor = WatchTheme.SURFACE_DARK,
                strokeColor = WatchTheme.BORDER_SUBTLE,
                strokeDp = 0.8f,
                radiusDp = 12f,
            )
            val hp = WatchTheme.dpInt(context, 10f)
            val vp = WatchTheme.dpInt(context, 3f)
            setPadding(hp, vp, hp, vp)
        }

        loginBtn = HoldActionButton(context, isPill = true).apply {
            label = "奇瑞账号登录"
            accentColor = WatchTheme.ELECTRIC_CYAN
            isActiveState = true
            riskLevel = 1
            onTrigger = { onLoginClick?.invoke() }
        }

        backBtn = HoldActionButton(context, isPill = true).apply {
            label = "返回主页"
            accentColor = WatchTheme.TEXT_SECONDARY
            riskLevel = 1
            onTrigger = { onBackToCockpit?.invoke() }
        }

        val pillW = WatchTheme.dpInt(context, 148f)
        val pillH = WatchTheme.dpInt(context, 36f)

        col.addView(brandBadge, LinearLayout.LayoutParams(WatchTheme.dpInt(context, 54f), WatchTheme.dpInt(context, 54f)))
        col.addView(title, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        col.addView(brandSub, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        col.addView(bleBadge, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = WatchTheme.dpInt(context, 10f)
        })
        col.addView(loginBtn, LinearLayout.LayoutParams(pillW, pillH).apply {
            bottomMargin = WatchTheme.dpInt(context, 7f)
        })
        col.addView(backBtn, LinearLayout.LayoutParams(WatchTheme.dpInt(context, 112f), WatchTheme.dpInt(context, 33f)))

        addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun update(bleSupported: Boolean, busy: Boolean) {
        bleBadge.text = if (bleSupported) "BLE 硬件就绪 · 无网可蓝牙控车" else "未检测到 BLE 硬件"
        loginBtn.isLoading = busy
        loginBtn.isEnabled = !busy
        backBtn.isEnabled = !busy
    }
}

/**
 * Circular OLED login page for standalone Chery account sign-in on watch.
 * Redesigned with Chery Fulwin crest header; returns to main cockpit without blocking.
 */
@SuppressLint("WearPasswordInput")
class LoginPageView(context: Context) : ScrollView(context) {
    private val phoneInput: EditText
    private val passwordInput: EditText
    private val submitBtn: HoldActionButton
    private val backBtn: HoldActionButton

    var onSubmit: ((phone: String, password: String) -> Unit)? = null
    var onBack: (() -> Unit)? = null

    init {
        setBackgroundColor(WatchTheme.PURE_BLACK)
        isFillViewport = true
        isVerticalScrollBarEnabled = false

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val hPad = WatchTheme.dpInt(context, 26f)
            val vPad = WatchTheme.dpInt(context, 20f)
            setPadding(hPad, vPad, hPad, WatchTheme.dpInt(context, 26f))
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val miniBadge = createCheryBrandBadge(context, 32f)
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(WatchTheme.dpInt(context, 8f), 0, 0, 0)
        }
        titleCol.addView(TextView(context).apply {
            text = "奇瑞账号登录"
            textSize = 14.5f
            typeface = WatchTheme.boldTypeface
            setTextColor(WatchTheme.TEXT_PRIMARY)
        })
        titleCol.addView(TextView(context).apply {
            text = "云控与开通钥匙需登录 · 蓝牙可离线用"
            textSize = 9.5f
            setTextColor(WatchTheme.TEXT_SECONDARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        headerRow.addView(miniBadge, LinearLayout.LayoutParams(WatchTheme.dpInt(context, 32f), WatchTheme.dpInt(context, 32f)))
        headerRow.addView(titleCol, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        phoneInput = styledInput(context, "11位奇瑞账号手机号", InputType.TYPE_CLASS_PHONE)
        passwordInput = styledInput(
            context,
            "账号密码",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
        ).apply {
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }

        submitBtn = HoldActionButton(context, isPill = true).apply {
            label = "登录奇瑞账号"
            accentColor = WatchTheme.ELECTRIC_CYAN
            isActiveState = true
            riskLevel = 1
            onTrigger = {
                val p = phoneInput.text.toString().trim()
                val secret = passwordInput.text.toString()
                passwordInput.text.clear()
                onSubmit?.invoke(p, secret)
            }
        }

        backBtn = HoldActionButton(context, isPill = true).apply {
            label = "返回主页"
            accentColor = WatchTheme.TEXT_SECONDARY
            riskLevel = 1
            onTrigger = { onBack?.invoke() }
        }

        val inputH = WatchTheme.dpInt(context, 36f)
        val gap = WatchTheme.dpInt(context, 7f)

        col.addView(headerRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = WatchTheme.dpInt(context, 10f)
        })
        col.addView(phoneInput, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, inputH).apply { bottomMargin = gap })
        col.addView(passwordInput, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, inputH).apply {
            bottomMargin = WatchTheme.dpInt(context, 9f)
        })
        col.addView(submitBtn, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, WatchTheme.dpInt(context, 36f)).apply {
            bottomMargin = gap
        })
        col.addView(backBtn, LinearLayout.LayoutParams(WatchTheme.dpInt(context, 112f), WatchTheme.dpInt(context, 33f)))

        addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private fun styledInput(context: Context, hintText: String, type: Int): EditText = EditText(context).apply {
        hint = hintText
        inputType = type
        setSingleLine(true)
        textSize = 12.5f
        setTextColor(WatchTheme.TEXT_PRIMARY)
        setHintTextColor(WatchTheme.TEXT_SECONDARY)
        gravity = Gravity.CENTER_VERTICAL
        background = WatchTheme.pillDrawable(
            context,
            fillColor = WatchTheme.SURFACE_DARK,
            strokeColor = WatchTheme.BORDER_SUBTLE,
            strokeDp = 1f,
            radiusDp = 18f,
        )
        val hPad = WatchTheme.dpInt(context, 14f)
        setPadding(hPad, 0, hPad, 0)
        setOnFocusChangeListener { _, hasFocus ->
            background = WatchTheme.pillDrawable(
                context,
                fillColor = if (hasFocus) WatchTheme.SURFACE_ELEVATED else WatchTheme.SURFACE_DARK,
                strokeColor = if (hasFocus) WatchTheme.ELECTRIC_CYAN else WatchTheme.BORDER_SUBTLE,
                strokeDp = if (hasFocus) 1.2f else 1f,
                radiusDp = 18f,
            )
        }
    }

    fun setBusy(busy: Boolean) {
        submitBtn.isLoading = busy
        submitBtn.isEnabled = !busy
        backBtn.isEnabled = !busy
        phoneInput.isEnabled = !busy
        passwordInput.isEnabled = !busy
    }
}

/**
 * Circular OLED vehicle selector page.
 */
class CarPickerPageView(context: Context) : ScrollView(context) {
    private val listContainer: LinearLayout
    private val emptyHint: TextView
    private val refreshBtn: HoldActionButton
    private val backBtn: HoldActionButton
    private val logoutBtn: HoldActionButton

    var onSelectCar: ((CloudCar) -> Unit)? = null
    var onRefreshCars: (() -> Unit)? = null
    var onBackToCockpit: (() -> Unit)? = null
    var onLogout: (() -> Unit)? = null

    init {
        setBackgroundColor(WatchTheme.PURE_BLACK)
        isFillViewport = true
        isVerticalScrollBarEnabled = false

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val hPad = WatchTheme.dpInt(context, 24f)
            val vPad = WatchTheme.dpInt(context, 24f)
            setPadding(hPad, vPad, hPad, vPad)
        }

        val title = TextView(context).apply {
            text = "选择车辆"
            textSize = 15f
            typeface = WatchTheme.boldTypeface
            setTextColor(WatchTheme.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, WatchTheme.dpInt(context, 10f))
        }

        emptyHint = TextView(context).apply {
            text = "暂未获取到云端车辆，可刷新或返回主页"
            textSize = 11f
            setTextColor(WatchTheme.TEXT_SECONDARY)
            gravity = Gravity.CENTER
            setPadding(0, WatchTheme.dpInt(context, 4f), 0, WatchTheme.dpInt(context, 10f))
            visibility = View.GONE
        }

        listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        refreshBtn = HoldActionButton(context, isPill = true).apply {
            icon = WatchIcon.REFRESH
            label = "刷新车辆"
            accentColor = WatchTheme.ELECTRIC_CYAN
            riskLevel = 1
            onTrigger = { onRefreshCars?.invoke() }
        }

        backBtn = HoldActionButton(context, isPill = true).apply {
            label = "返回主页"
            accentColor = WatchTheme.TEXT_SECONDARY
            riskLevel = 1
            onTrigger = { onBackToCockpit?.invoke() }
        }

        logoutBtn = HoldActionButton(context, isPill = true).apply {
            label = "退出登录"
            accentColor = WatchTheme.THERMAL_CORAL
            riskLevel = 1
            onTrigger = { onLogout?.invoke() }
        }

        val pillW = WatchTheme.dpInt(context, 138f)
        col.addView(title, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        col.addView(emptyHint, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        col.addView(listContainer, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        col.addView(refreshBtn, LinearLayout.LayoutParams(pillW, WatchTheme.dpInt(context, 36f)).apply {
            topMargin = WatchTheme.dpInt(context, 6f)
            bottomMargin = WatchTheme.dpInt(context, 6f)
        })
        col.addView(backBtn, LinearLayout.LayoutParams(WatchTheme.dpInt(context, 116f), WatchTheme.dpInt(context, 33f)).apply {
            bottomMargin = WatchTheme.dpInt(context, 6f)
        })
        col.addView(logoutBtn, LinearLayout.LayoutParams(WatchTheme.dpInt(context, 116f), WatchTheme.dpInt(context, 32f)))

        addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun update(cars: List<CloudCar>, busy: Boolean) {
        listContainer.removeAllViews()
        emptyHint.visibility = if (cars.isEmpty()) View.VISIBLE else View.GONE
        for (car in cars) {
            val card = HoldActionButton(context, isPill = true).apply {
                label = car.displayModelName
                subLabel = car.displayPlateOrVin
                accentColor = WatchTheme.ELECTRIC_CYAN
                isActiveState = true
                riskLevel = 1
                isEnabled = !busy
                onTrigger = { onSelectCar?.invoke(car) }
            }
            listContainer.addView(
                card,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, WatchTheme.dpInt(context, 48f)).apply {
                    bottomMargin = WatchTheme.dpInt(context, 8f)
                },
            )
        }
        refreshBtn.isLoading = busy
        refreshBtn.isEnabled = !busy
        backBtn.isEnabled = !busy
        logoutBtn.isEnabled = !busy
    }
}
