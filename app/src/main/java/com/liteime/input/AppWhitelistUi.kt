package com.liteime.input

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.text.Collator
import java.util.Locale

/**
 * 应用白名单的两个弹窗（纯 framework View，沿用设置页风格）：
 *  - 管理弹窗：已选应用列表（移除、单独开关英文按键键盘）
 *  - 添加弹窗：带桌面入口的应用列表，按应用名/包名搜索，点选即加入
 *
 * 应用列表只在打开「添加应用」时向 PackageManager 查询一次；离开弹窗即释放，不做全局缓存。
 * 图标/名称在构建行时按需加载，不申请 QUERY_ALL_PACKAGES。
 */
class AppWhitelistUi(
    private val activity: Activity,
    private val prefs: SharedPreferences,
    private val palette: Palette,
    private val onChanged: () -> Unit
) {

    data class Palette(
        val dialogTheme: Int,
        val text: Int,
        val sub: Int,
        val muted: Int,
        val surface: Int,
        val tonal: Int,
        val outline: Int,
        val primary: Int,
        val primaryContainer: Int,
        val onPrimaryContainer: Int,
        val primaryBorder: Int,
        val warnBg: Int,
        val warnFg: Int,
        val warnBorder: Int,
        val okBg: Int,
        val okFg: Int
    )

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density + 0.5f).toInt()

    private fun rounded(fill: Int, radiusPx: Int, strokePx: Int = 0, strokeColor: Int = 0): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(fill)
            if (strokePx > 0) setStroke(strokePx, strokeColor)
        }
    }

    private fun ripple(fill: Int, radiusPx: Int, strokePx: Int = 0, strokeColor: Int = 0): Drawable {
        val content = rounded(fill, radiusPx, strokePx, strokeColor)
        return RippleDrawable(
            ColorStateList.valueOf(LiteTheme.withAlpha(palette.primary, 0x24)),
            content,
            rounded(Color.WHITE, radiusPx)
        )
    }

    private fun textView(text: String, sizeSp: Float, color: Int, bold: Boolean = false): TextView {
        return TextView(activity).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(color)
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            includeFontPadding = false
        }
    }

    private fun pill(text: String, fill: Int, fg: Int, border: Int): TextView {
        return textView(text, 12.5f, fg).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(7), dp(10), dp(7))
            isClickable = true
            isFocusable = true
            background = ripple(fill, dp(999), dp(1), border)
        }
    }

    private fun appLabel(pkg: String): String {
        return try {
            val pm = activity.packageManager
            pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
        } catch (_: Throwable) {
            pkg
        }
    }

    private fun appIcon(pkg: String): Drawable? {
        val pm = activity.packageManager
        return try {
            pm.getApplicationIcon(pkg)
        } catch (_: Throwable) {
            try {
                pm.defaultActivityIcon
            } catch (_: Throwable) {
                null
            }
        }
    }

    // ---------------- 管理弹窗 ----------------

    fun showManage() {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(6), dp(20), dp(4))
        }
        val summary = textView("", 13f, palette.sub).apply { setLineSpacing(0f, 1.15f) }
        root.addView(summary, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val listBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = TrackpadScrollView(activity).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(listBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        root.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        )

        val note = textView(
            "名单内的应用不会调用轻输入的中文输入：外接键盘按键全部交给应用自己处理，也不显示候选窗。\n" +
                "「英文按键键盘」只发送原始 Android 键码，供小小容器等需要按键输入的容器使用；不需要时可单独关闭。",
            12.5f, palette.muted
        ).apply { setLineSpacing(0f, 1.18f) }
        root.addView(
            note,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
        )

        val dlg = AlertDialog.Builder(activity, palette.dialogTheme)
            .setTitle("应用白名单")
            .setView(root)
            .setNegativeButton("关闭", null)
            .setNeutralButton("添加应用", null)
            .create()

        fun refreshList() {
            val enabled = prefs.getBoolean(AppWhitelistStore.KEY_ENABLED, true)
            val pkgs = AppWhitelistStore.packages(prefs).toList()
            summary.text = when {
                !enabled -> "总开关已关闭：当前所有应用都按普通方式使用轻输入。可在设置页「应用白名单」卡片重新开启。"
                pkgs.isEmpty() -> "还没有添加应用。点右上角「添加应用」选择不调用轻输入的 App。"
                else -> "已添加 ${pkgs.size} 个应用（总开关已开启）。点「移除」可移出白名单，配置立即生效。"
            }
            listBox.removeAllViews()
            if (pkgs.isEmpty()) {
                scroll.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56))
                listBox.addView(
                    textView("暂无已选应用", 13f, palette.muted).apply {
                        gravity = Gravity.CENTER
                        setPadding(0, dp(14), 0, dp(14))
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                )
                return
            }
            val wanted = dp(24 + pkgs.size * 82)
            scroll.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                minOf(dp(380), maxOf(dp(96), wanted))
            )
            for (pkg in pkgs) {
                listBox.addView(buildManagedRow(pkg, ::refreshList), LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) })
            }
        }

        dlg.show()
        refreshList()
        dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            showAdd {
                refreshList()
            }
        }
    }

    private fun buildManagedRow(pkg: String, refreshList: () -> Unit): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(8), dp(8))
            background = rounded(palette.tonal, dp(14), dp(1), palette.outline)
        }
        val icon = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(appIcon(pkg))
        }
        row.addView(icon, LinearLayout.LayoutParams(dp(34), dp(34)).apply { rightMargin = dp(10) })

        val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val label = appLabel(pkg)
        col.addView(textView(label, 14.5f, palette.text, true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        col.addView(
            textView(pkg, 11.5f, palette.sub).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) }
        )
        val rawBtn = pill("", palette.surface, palette.onPrimaryContainer, palette.primaryBorder)
        fun styleRaw(on: Boolean) {
            if (on) {
                rawBtn.text = "英文按键键盘：已开启"
                rawBtn.setTextColor(palette.onPrimaryContainer)
                rawBtn.background = ripple(palette.primaryContainer, dp(999), dp(1), palette.primary)
            } else {
                rawBtn.text = "英文按键键盘：已关闭"
                rawBtn.setTextColor(palette.sub)
                rawBtn.background = ripple(palette.tonal, dp(999), dp(1), palette.outline)
            }
        }
        styleRaw(AppWhitelistStore.isRawKeyboardEnabled(prefs, pkg))
        rawBtn.setOnClickListener {
            val next = !AppWhitelistStore.isRawKeyboardEnabled(prefs, pkg)
            AppWhitelistStore.setRawKeyboardEnabled(prefs, pkg, next)
            styleRaw(next)
            onChanged()
        }
        col.addView(rawBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })

        val remove = pill("移除", palette.warnBg, palette.warnFg, palette.warnBorder)
        remove.setOnClickListener {
            AppWhitelistStore.remove(prefs, pkg)
            refreshList()
            onChanged()
        }
        row.addView(remove)
        return row
    }

    // ---------------- 添加应用弹窗 ----------------

    private class LauncherApp(val pkg: String, val label: String, val icon: Drawable?)

    private fun loadLauncherApps(): List<LauncherApp> {
        val pm = activity.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = try {
            pm.queryIntentActivities(intent, 0)
        } catch (_: Throwable) {
            emptyList()
        }
        val self = activity.packageName
        val seen = HashMap<String, LauncherApp>()
        for (ri in resolved) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (pkg == self || seen.containsKey(pkg)) continue
            val label = try {
                ri.loadLabel(pm).toString().trim().ifEmpty { pkg }
            } catch (_: Throwable) {
                pkg
            }
            val icon = try {
                ri.loadIcon(pm)
            } catch (_: Throwable) {
                null
            }
            seen[pkg] = LauncherApp(pkg, label, icon)
        }
        val collator = Collator.getInstance(Locale.CHINA)
        return seen.values.sortedWith { a, b -> collator.compare(a.label, b.label) }
    }

    private fun showAdd(onListChanged: () -> Unit) {
        val all = loadLauncherApps()
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(4))
        }
        val search = EditText(activity).apply {
            hint = "搜索应用名或包名"
            textSize = 14.5f
            setTextColor(palette.text)
            setHintTextColor(palette.muted)
            setSingleLine(true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(palette.tonal, dp(12), dp(1), palette.outline)
        }
        root.addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val countHint = textView("", 12f, palette.muted).apply { setPadding(dp(2), dp(8), dp(2), dp(2)) }
        root.addView(countHint, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val listBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = TrackpadScrollView(activity).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(listBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        root.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(340)).apply { topMargin = dp(4) }
        )

        val dlg = AlertDialog.Builder(activity, palette.dialogTheme)
            .setTitle("添加应用")
            .setView(root)
            .setNegativeButton("完成", null)
            .create()

        fun rebuild() {
            val q = search.text?.toString()?.trim().orEmpty()
            val selected = AppWhitelistStore.packages(prefs)
            val shown = if (q.isEmpty()) all else all.filter {
                it.label.contains(q, ignoreCase = true) || it.pkg.contains(q, ignoreCase = true)
            }
            countHint.text = if (q.isEmpty()) {
                "共 ${all.size} 个带桌面入口的应用，点一下即加入白名单；已选 ${selected.size} 个"
            } else {
                "找到 ${shown.size} 个匹配应用；已选 ${selected.size} 个"
            }
            listBox.removeAllViews()
            if (shown.isEmpty()) {
                listBox.addView(
                    textView(
                        if (all.isEmpty()) {
                            "没有找到带桌面入口的应用\n\n若系统刚弹出「轻输入正在尝试读取应用列表」，请先点「允许」，再完全关闭轻输入并重新打开（或重启设备），之后回到这里就能看到应用列表。"
                        } else {
                            "没有匹配的应用，换个关键词试试"
                        },
                        13f, palette.muted
                    ).apply {
                        gravity = Gravity.CENTER
                        setLineSpacing(0f, 1.2f)
                        setPadding(dp(10), dp(24), dp(10), dp(24))
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                )
                return
            }
            for (app in shown) {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(58)
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    background = ripple(palette.tonal, dp(12), dp(1), palette.outline)
                    isClickable = true
                    isFocusable = true
                }
                val icon = ImageView(activity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setImageDrawable(app.icon)
                }
                row.addView(icon, LinearLayout.LayoutParams(dp(32), dp(32)).apply { rightMargin = dp(10) })
                val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                col.addView(textView(app.label, 14.5f, palette.text, true).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                if (app.label != app.pkg) {
                    col.addView(textView(app.pkg, 11.5f, palette.sub).apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(1)
                    })
                }
                row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
                val cb = CheckBox(activity).apply {
                    isChecked = selected.contains(app.pkg)
                    isClickable = false
                    isFocusable = false
                }
                row.addView(cb)
                row.setOnClickListener {
                    val nowSelected = !AppWhitelistStore.packages(prefs).contains(app.pkg)
                    if (nowSelected) AppWhitelistStore.add(prefs, app.pkg) else AppWhitelistStore.remove(prefs, app.pkg)
                    cb.isChecked = nowSelected
                    onChanged()
                    onListChanged()
                    rebuild()
                }
                listBox.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(5)
                })
            }
        }

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (dlg.isShowing) rebuild()
            }
        })
        dlg.show()
        rebuild()
    }
}