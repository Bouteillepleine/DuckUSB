package com.strawing.duckusb.zygisk

import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.strawing.duckusb.common.Config
import com.strawing.duckusb.common.DuckConfig
import com.google.android.material.R as MR

class ScopeActivity : AppCompatActivity() {

    private data class Entry(val label: String, val pkg: String, val system: Boolean)

    private var config = DuckConfig()
    private var loaded = false
    private lateinit var note: TextView
    private lateinit var search: EditText
    private val selected = LinkedHashSet<String>()
    private var all: List<Entry> = emptyList()
    private var shown: List<Entry> = emptyList()
    private lateinit var adapter: Adapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), 0)
        }

        container.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(TextView(this@ScopeActivity).apply {
                text = "←"
                gravity = android.view.Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                setTextColor(attr(MR.attr.colorOnSurface))
                contentDescription = "Back"
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
                isClickable = true
                isFocusable = true
                setOnClickListener { finish() }
            })
            addView(TextView(this@ScopeActivity).apply {
                text = "Choose apps"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(attr(MR.attr.colorOnSurface))
            })
        })

        note = TextView(this).apply {
            text = "Loading…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(attr(MR.attr.colorOnSurfaceVariant))
            setPadding(dp(4), 0, dp(4), dp(8))
        }
        container.addView(note)

        search = EditText(this).apply {
            hint = "Search apps"
            setSingleLine()
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = filter(s?.toString().orEmpty())
            })
        }
        container.addView(search)

        val list = ListView(this).apply {
            divider = null
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
            ).apply { weight = 1f }
        }
        adapter = Adapter()
        list.adapter = adapter
        container.addView(list)

        setContentView(container)
        ViewCompat.setOnApplyWindowInsetsListener(container) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(dp(12), bars.top + dp(8), dp(12), bars.bottom)
            insets
        }

        load()
    }

    override fun onPause() {
        super.onPause()
        save()
    }

    private fun load() {
        val pm = packageManager
        val own = packageName
        Root.writer.execute {
            val read = runCatching { Root.readConfig() }.getOrNull()
            val targets = read?.targets.orEmpty()
            val entries = ArrayList<Entry>()
            runCatching {
                for (info in pm.getInstalledApplications(0)) {
                    if (info.packageName == own) continue
                    if (info.packageName in Config.SPARE_PACKAGES) continue
                    val system = info.flags and ApplicationInfo.FLAG_SYSTEM != 0
                    entries += Entry(
                        label = runCatching { pm.getApplicationLabel(info).toString() }.getOrDefault(info.packageName),
                        pkg = info.packageName,
                        system = system,
                    )
                }
                entries.sortWith(
                    compareByDescending<Entry> { it.pkg in targets }
                        .thenBy { it.label.lowercase() }
                )
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (read == null) {
                    note.text = "Could not read the module configuration, so nothing here will be saved. Check root access and reopen."
                    return@runOnUiThread
                }
                config = read
                selected.clear()
                selected.addAll(read.targets)
                note.text = when {
                    !read.frameworkMode || !read.hookSystemServer ->
                        "Framework mode is off, so nothing is spoofed yet. Turn it on in the Behaviour tab, then reboot."
                    read.frameworkAllApps ->
                        "\"Cover every app\" is on, so this list is ignored. Every app already reads USB debugging as off."
                    else ->
                        "Ticked apps read USB debugging as off. Nothing is injected into them unless Mask the USB function list is on. An app that is already open picks the change up after you close and reopen it."
                }
                all = entries
                loaded = true
                filter(search.text?.toString().orEmpty())
            }
        }
    }

    private fun filter(query: String) {
        val q = query.trim().lowercase()
        shown = if (q.isEmpty()) all else all.filter {
            it.label.lowercase().contains(q) || it.pkg.lowercase().contains(q)
        }
        adapter.notifyDataSetChanged()
    }

    private fun save() {
        if (!loaded || selected == config.targets) return
        val next = config.copy(targets = LinkedHashSet(selected))
        val app = applicationContext
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        Root.writer.execute {
            runCatching {
                val written = Root.writeConfig(next)
                val synced = written && Root.syncPackages(next)
                if (written) {
                    main.post { config = next }
                    ServiceClient.push(app, next)
                    Root.refreshDescription()
                }
                val problem = when {
                    !written -> "Could not write the module configuration, the app list was not saved"
                    !synced -> "The app list was saved, but the injection list could not be updated"
                    else -> null
                }
                if (problem != null) main.post { Toast.makeText(app, problem, Toast.LENGTH_LONG).show() }
            }
        }
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount(): Int = shown.size
        override fun getItem(position: Int): Any = shown[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val entry = shown[position]
            val row = (convertView as? LinearLayout) ?: buildRow()
            val icon = row.getChildAt(0) as ImageView
            val text = row.getChildAt(1) as LinearLayout
            val label = text.getChildAt(0) as TextView
            val pkg = text.getChildAt(1) as TextView
            val check = row.getChildAt(2) as CheckBox

            label.text = entry.label
            pkg.text = if (entry.system) "${entry.pkg} · system" else entry.pkg
            icon.setImageDrawable(
                runCatching { packageManager.getApplicationIcon(entry.pkg) }.getOrNull()
            )
            check.setOnCheckedChangeListener(null)
            check.isChecked = entry.pkg in selected
            check.contentDescription = entry.label
            check.setOnCheckedChangeListener { _, value ->
                if (value) selected.add(entry.pkg) else selected.remove(entry.pkg)
            }
            row.setOnClickListener { check.isChecked = !check.isChecked }
            return row
        }

        private fun buildRow(): LinearLayout {
            val row = LinearLayout(this@ScopeActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(10), dp(8), dp(10))
            }
            row.addView(ImageView(this@ScopeActivity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            })
            val text = LinearLayout(this@ScopeActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, dp(12), 0)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            text.addView(TextView(this@ScopeActivity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(attr(MR.attr.colorOnSurface))
            })
            text.addView(TextView(this@ScopeActivity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(attr(MR.attr.colorOnSurfaceVariant))
            })
            row.addView(text)
            row.addView(CheckBox(this@ScopeActivity))
            return row
        }
    }

    private fun attr(attrId: Int, fallback: Int = Color.GRAY): Int {
        val value = TypedValue()
        return if (theme.resolveAttribute(attrId, value, true)) value.data else fallback
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
}
