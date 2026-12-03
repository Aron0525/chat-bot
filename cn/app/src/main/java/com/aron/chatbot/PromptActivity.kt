package com.aron.chatbot

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.aron.chatbot.jev.PromptCatalog
import com.aron.chatbot.jev.PromptStore
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * 提示词查看与编辑。
 *
 * 一屏列表列出所有会发给模型的提示词，点进去看得到当前**真正生效**的那份文本
 * （改过就是改过的，没改就是默认的），可以直接改、可以预览发送时的样子、
 * 也可以一条一条恢复默认。
 *
 * 只改模板文本，不改请求结构 —— 占位符留着的（{count} / {style} 之类）由代码在
 * 发请求时填，用户就算删掉也不会崩，只是那部分内容不再动态。
 */
class PromptActivity : AppCompatActivity() {

    private val accent = Color.parseColor("#3A7AFE")
    private val ink = Color.parseColor("#111827")
    private val sub = Color.parseColor("#6B7280")
    private val green = Color.parseColor("#16A34A")

    /** 正在编辑的条目；null 表示现在在列表页。 */
    private var editing: PromptCatalog.Item? = null

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).roundToInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.setBackgroundColor(Color.parseColor("#F2F3F5"))
        showList()
    }

    override fun onBackPressed() {
        if (editing != null) showList() else super.onBackPressed()
    }

    // ------------------------------------------------------------------ 列表

    private fun showList() {
        editing = null
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(28))
        }
        root.padForSystemBars()
        scroll.addView(root)

        root.addView(backRow("设置") { finish() })
        root.addView(header("提示词"))
        root.addView(text(
            "下面这些就是运行时真正发给模型的文本。改过的只存在这台手机上，" +
                "「恢复默认」随时能还原；带 {占位符} 的地方由 App 在发请求时填具体内容。",
            12f, sub
        ).apply { setPadding(0, dp(6), 0, dp(4)) })

        val changed = PromptStore.customizedCount()
        if (changed > 0) {
            root.addView(text("已修改 $changed 条", 12f, green, bold = true)
                .apply { setPadding(0, dp(8), 0, 0) })
        }

        PromptCatalog.ITEMS.forEach { item ->
            val c = card()
            val titleRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            titleRow.addView(text(item.title, 15.5f, ink, bold = true).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            val custom = PromptStore.isCustomized(item.id)
            titleRow.addView(tag(if (custom) "已修改" else "默认", custom))
            c.addView(titleRow)
            c.addView(text(item.note, 11.5f, sub).apply { setPadding(0, dp(4), 0, 0) })
            c.addView(text(previewLine(PromptStore.template(item.id)), 11f,
                Color.parseColor("#9CA3AF")).apply {
                setPadding(0, dp(8), 0, 0)
                maxLines = 2
            })
            c.setOnClickListener { showEditor(item) }
            root.addView(c)
        }

        if (changed > 0) {
            root.addView(primaryBtn("全部恢复默认") {
                AlertDialog.Builder(this)
                    .setTitle("全部恢复默认")
                    .setMessage("把改过的 $changed 条提示词全部还原成出厂文本。")
                    .setPositiveButton("恢复") { _, _ ->
                        PromptStore.resetAll()
                        showList()
                        Toast.makeText(this, "已全部恢复默认", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            })
        }

        setContentView(scroll)
    }

    /** 列表上的两行摘要：压掉换行，太长截断。 */
    private fun previewLine(s: String): String =
        s.replace("\n", " ").replace(Regex("\\s+"), " ").trim().let {
            if (it.length > 90) it.take(90) + "…" else it
        }

    // ------------------------------------------------------------------ 编辑

    private fun showEditor(item: PromptCatalog.Item) {
        editing = item
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(28))
        }
        root.padForSystemBars()
        scroll.addView(root)

        root.addView(backRow("提示词列表") { showList() })
        root.addView(header(item.title))
        root.addView(text(item.note, 12f, sub).apply { setPadding(0, dp(4), 0, dp(2)) })

        val custom = PromptStore.isCustomized(item.id)
        root.addView(text(if (custom) "当前：已修改" else "当前：默认文本",
            if (custom) 12f else 11.5f, if (custom) green else sub, bold = custom)
            .apply { setPadding(0, dp(6), 0, 0) })

        // 占位符说明：只在模板里真有这些占位符时才列，免得用户以为是必填项。
        val used = PromptCatalog.placeholdersIn(PromptStore.template(item.id))
        val known = item.placeholders.filter { it.first in used }
        if (known.isNotEmpty()) {
            val ph = StringBuilder("可用占位符：")
            known.forEach { (name, desc) -> ph.append("\n{").append(name).append("}  ").append(desc) }
            root.addView(text(ph.toString(), 11f, sub).apply { setPadding(0, dp(8), 0, 0) })
        }

        val box = EditText(this).apply {
            setText(PromptStore.template(item.id))
            textSize = 13.5f
            setTextColor(ink)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = round(dp(10), Color.WHITE)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            gravity = Gravity.TOP or Gravity.START
            minLines = 12
            if (item.rawJson) typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(10) }
        }
        root.addView(box)

        val previewLabel = text("", 11.5f, sub).apply {
            setPadding(dp(12), dp(12), dp(12), dp(12))
            visibility = View.GONE
            background = round(dp(10), Color.parseColor("#EEF1F5"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(10) }
        }
        root.addView(previewLabel)

        root.addView(cardBtn("预览发送时的样子") {
            val filled = PromptStore.fill(box.text.toString(), item.sample)
            previewLabel.text = filled
            previewLabel.visibility = View.VISIBLE
        })

        root.addView(primaryBtn("保存这条提示词") {
            val body = box.text.toString()
            if (item.rawJson && body.isNotBlank() && !isJsonObject(body)) {
                AlertDialog.Builder(this)
                    .setTitle("这段 JSON 解析不了")
                    .setMessage("保存后判断接口会退回默认问题集，等于这次修改不生效。仍然保存？")
                    .setPositiveButton("仍然保存") { _, _ -> commit(item, body) }
                    .setNegativeButton("回去改", null)
                    .show()
                return@primaryBtn
            }
            commit(item, body)
        })

        if (custom) {
            root.addView(cardBtn("恢复这条的默认文本") {
                PromptStore.reset(item.id)
                Toast.makeText(this, "已恢复默认", Toast.LENGTH_SHORT).show()
                showEditor(item)
            })
        }

        setContentView(scroll)
    }

    private fun commit(item: PromptCatalog.Item, body: String) {
        val kept = PromptStore.save(item.id, body)
        Toast.makeText(
            this,
            if (kept) "已保存，下一次请求生效" else "内容为空，已恢复默认文本",
            Toast.LENGTH_SHORT
        ).show()
        showList()
    }

    private fun isJsonObject(s: String): Boolean = try {
        JSONObject(s.trim()).length() > 0
    } catch (e: Exception) {
        false
    }

    // ------------------------------------------------------------------ atoms

    private fun backRow(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = "‹ $label"
        textSize = 13.5f
        setTextColor(accent)
        setPadding(0, 0, 0, dp(6))
        setOnClickListener { onClick() }
    }

    private fun tag(t: String, on: Boolean) = TextView(this).apply {
        text = t
        textSize = 10.5f
        gravity = Gravity.CENTER
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(if (on) green else sub)
        background = round(dp(7), if (on) Color.parseColor("#DCFCE7") else Color.parseColor("#EEF1F5"))
        setPadding(dp(8), dp(3), dp(8), dp(3))
    }

    private fun header(t: String) = text(t, 22f, ink, bold = true)
        .apply { setPadding(0, 0, 0, dp(4)) }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = round(dp(14), Color.WHITE)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        isClickable = true
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(10) }
    }

    private fun text(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color); if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun primaryBtn(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label; textSize = 15f; gravity = Gravity.CENTER; setTypeface(typeface, Typeface.BOLD)
        setTextColor(Color.WHITE); background = round(dp(12), accent)
        setPadding(dp(16), dp(13), dp(16), dp(13))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(18) }
        setOnClickListener { onClick() }
    }

    private fun cardBtn(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label; textSize = 14f; gravity = Gravity.CENTER; setTypeface(typeface, Typeface.BOLD)
        setTextColor(accent); background = round(dp(10), Color.WHITE, stroke = true)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(12) }
        setOnClickListener { onClick() }
    }

    private fun round(radius: Int, color: Int, stroke: Boolean = false) = GradientDrawable().apply {
        cornerRadius = radius.toFloat(); setColor(color); if (stroke) setStroke(dp(1), accent)
    }
}
