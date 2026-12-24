package dev.freedive

import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import java.time.LocalDate
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.roundToInt

internal object VoicePreference {
    var language = SpeechLanguage.DEVICE
}

private val Context.language get() = resources.configuration.locales[0].language

internal fun Destination.example(context: Context) = example(context.language)

internal fun PhoneTask.displayName(context: Context) = when (this) {
    is WebSearch -> site.label
    is Destination -> displayName(context.language)
    is MapSearch -> context.getString(R.string.map)
    is CalendarDay -> context.getString(R.string.day)
}

internal class CommandDialogs(
    private val activity: Activity,
    private val submit: (String) -> Unit,
    private val hasTimer: () -> Boolean,
    private val stopTimer: () -> Unit
) {
    private var current: AlertDialog? = null
    private val zh get() = activity.language == "zh"
    private fun dp(value: Int) = (activity.resources.displayMetrics.density * value).roundToInt()

    fun dismiss() {
        current?.dismiss()
        current = null
    }

    fun apps(entries: List<LaunchableApp>, selected: (LaunchableApp) -> Unit) {
        show(appPicker(activity, entries, selected))
    }

    fun timerFinished(): TextView? = current?.getButton(AlertDialog.BUTTON_NEUTRAL)?.apply {
        // Keep the result visible without dismissing the user's draft.
        setOnClickListener(null)
        isClickable = false
        isFocusable = false
        isAllCaps = false
        setTextColor(activity.getColor(R.color.pip_night_accent))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setText(R.string.timer_done)
        setAccessibilityDelegate(object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = TextView::class.java.name
            }
        })
    }

    private fun show(dialog: AlertDialog, onDismiss: () -> Unit = {}) {
        dismiss()
        current = dialog
        if (hasTimer()) {
            dialog.setButton(AlertDialog.BUTTON_NEUTRAL, activity.getString(R.string.stop)) { _, _ ->
                if (current === dialog && dialog.isShowing && hasTimer()) stopTimer()
            }
        }
        dialog.window?.apply {
            // Keep the button row above the keyboard in floating dialogs.
            @Suppress("DEPRECATION")
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        dialog.setOnDismissListener {
            if (current === dialog) current = null
            onDismiss()
        }
        dialog.show()
        // Older Android dialogs reserve only one row even when buttons stack.
        val actions = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.parent as? View
        val pane = actions?.parent as? ScrollView
        if (actions != null && pane != null) {
            actions.addOnLayoutChangeListener { bar, _, _, _, _, _, _, _, _ ->
                val height = bar.height + pane.paddingTop + pane.paddingBottom
                if (pane.minimumHeight != height) pane.minimumHeight = height
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(activity.getColor(R.color.pip_night_rose))
        dialog.window?.apply {
            val width = minOf(540, activity.resources.configuration.screenWidthDp - 32)
            setLayout(dp(width), WRAP_CONTENT)
            setBackgroundDrawable(GradientDrawable().apply {
                setColor(activity.getColor(R.color.pip_night))
                setStroke(dp(1), activity.getColor(R.color.pip_night_stroke))
                cornerRadius = dp(22).toFloat()
            })
            decorView.clipToOutline = true
        }
    }

    private fun column() = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(22), dp(12), dp(22), 0)
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    }

    private fun field(hint: Int, viewId: Int) = EditText(activity).apply {
        id = viewId
        setHint(hint)
        setSingleLine()
        minHeight = dp(52)
        isSaveEnabled = false
        setTextColor(Color.WHITE)
        setHintTextColor(activity.getColor(R.color.pip_night_muted))
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
    }

    fun catalog() {
        val content = column()
        val query = field(R.string.catalog_hint, R.id.catalog_query)
        content.addView(query)
        val results = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val help = TextView(activity).apply {
            setText(R.string.catalog_help)
            setPadding(0, dp(4), 0, dp(10))
        }
        results.addView(help)
        val list = ScrollView(activity).apply { addView(results) }
        content.addView(list, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f))
        val empty = TextView(activity).apply {
            setText(R.string.catalog_empty)
            setPadding(0, dp(12), 0, dp(12))
        }
        class Example(val button: Button, val original: String, val terms: String, val target: Destination?) {
            var request = original
        }
        val rows = mutableListOf<Example>()
        val dialog = AlertDialog.Builder(activity).setTitle(R.string.catalog_title).setView(content)
            .setPositiveButton(R.string.phrases, null)
            .setNegativeButton(R.string.close, null).create()
        fun add(english: String, chinese: String, aliases: String = "", target: Destination? = null) {
            val example = target?.example(activity) ?: if (zh) chinese else english
            val row = Button(activity, null, android.R.attr.borderlessButtonStyle).apply {
                isAllCaps = false
                text = example
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(2), dp(8), dp(2), dp(8))
                setTextColor(Color.WHITE)
                textSize = 17f
                minHeight = dp(50)
            }
            val item = Example(row, example, "$english $chinese $aliases", target)
            row.setOnClickListener {
                if (current !== dialog || !dialog.isShowing) return@setOnClickListener
                dismiss()
                submit(item.request)
            }
            results.addView(row, MATCH_PARENT, WRAP_CONTENT)
            rows.add(item)
        }
        add("Set a timer for 5 minutes", "倒计时5分钟", "countdown timer 计时器")
        add("What is 15% of 80?", "80的15%是多少？", "percentage percent math 百分比")
        add("What is 18 times 4?", "十八乘以四", "calculate math arithmetic 计算 算术")
        add("Convert 5 miles to km", "把5英里换成公里", "distance units convert length 换算 长度")
        add("72 F to C", "72华氏度转摄氏度", "temperature fahrenheit celsius 温度")
        add("1000 sq ft to m²", "1000平方英尺转平方米", "area square feet acres hectares 面积 公顷")
        add("1.5 hours to minutes", "1.5小时等于多少分钟？", "duration seconds weeks 时长 秒 周")
        add("Search maps for Tide Park", "在地图上搜索潮汐公园", "place 地点")
        val tomorrow = LocalDate.now().plusDays(1)
        add("Open calendar on $tomorrow", "打开日历 $tomorrow", "date 日期")
        add("How much battery is left?", "还剩多少电？", "battery level 电量")
        add("Is my phone charging?", "手机在充电吗？", "charging status 充电状态")
        add("How much storage is free?", "还剩多少存储空间？", "free space 剩余空间")
        add("How long since boot?", "开机多久了？", "uptime 开机时长")
        add("What Android version am I running?", "安卓版本是多少？")
        add("What time is it?", "现在几点？", "local time 当前时间")
        add("What time is it in Tokyo?", "东京现在几点？", "world clock time zone UTC 世界时钟 时区")
        add("9 am in Vancouver to Tokyo", "北京时间 09:00 是温哥华几点？", "meeting time zone convert 会议 时差 时区")
        add("What day is it today?", "今天星期几？", "today date 日期")
        for (destination in Destination.entries) {
            add("Open ${destination.title}", "打开${destination.chineseName}",
                destination.aliases.joinToString(" "), destination)
        }
        add("Where is Tide?", "Tide 在哪？", "find 潮汐")
        add("Open Reef", "打开 Reef", "珊瑚礁")
        add("Circle Tide", "圈出 Tide", "mark ink 潮汐 标注")
        add("Point to Reef", "指向 Reef", "arrow ink 珊瑚礁 标注 箭头")
        add("Underline Tide", "给 Tide 画下划线", "mark ink 潮汐 标注")
        add("Draw a wave", "画一道波浪", "ink sketch 标注")
        add("Draw a star", "画星星", "ink sketch 标注")
        add("Draw a heart", "画爱心", "ink sketch 标注")
        results.addView(empty.apply { visibility = View.GONE })
        query.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val key = s.toString().trim()
                help.visibility = if (key.isEmpty()) View.VISIBLE else View.GONE
                var any = false
                for (row in rows) {
                    val example = if (row.terms.contains(key, ignoreCase = true)) row.original
                        else row.target?.let { translatedExample(it, key) }
                    row.button.visibility = if (example == null) View.GONE else View.VISIBLE
                    if (example == null) continue
                    any = true
                    if (row.request != example) {
                        row.request = example
                        row.button.text = example
                    }
                }
                empty.visibility = if (any) View.GONE else View.VISIBLE
                list.scrollTo(0, 0)
            }
        })
        show(dialog)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (current === dialog && dialog.isShowing) phrases()
        }
    }

    private fun phrases() {
        val saved = PersonalPhrases(activity)
        val content = column()
        val input = field(R.string.phrase_hint, R.id.phrase_text)
        val choices = listOf(activity.getString(R.string.phrase_destination)) +
            Destination.entries.map { it.displayName(activity) }
        val destination = Spinner(activity).apply {
            id = R.id.phrase_destination
            minimumHeight = dp(52)
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_item, choices).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
        }
        val help = TextView(activity).apply {
            setText(R.string.phrase_help)
            setPadding(0, dp(8), 0, dp(12))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        content.addView(input)
        content.addView(destination)
        content.addView(help)
        content.addView(rows)
        val pane = ScrollView(activity).apply { addView(content) }
        val dialog = AlertDialog.Builder(activity).setTitle(R.string.phrases).setView(pane)
            .setPositiveButton(R.string.phrase_save, null)
            .setNegativeButton(R.string.close, null).create()

        fun refresh() {
            rows.removeAllViews()
            for ((name, target) in saved.entries) {
                val row = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
                row.addView(TextView(activity).apply {
                    val label = target?.displayName(activity) ?: activity.getString(R.string.phrase_inactive)
                    text = activity.getString(R.string.phrase_detail, name, label)
                    setTextColor(Color.WHITE)
                    setPadding(0, dp(8), dp(6), dp(8))
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                row.addView(Button(activity, null, android.R.attr.borderlessButtonStyle).apply {
                    id = R.id.phrase_remove
                    setText(R.string.phrase_remove)
                    isAllCaps = false
                    setTextColor(activity.getColor(R.color.pip_night_rose))
                    contentDescription = activity.getString(R.string.phrase_forget, name)
                    setOnClickListener {
                        if (current === dialog && dialog.isShowing && row.parent === rows) {
                            saved.forget(name)
                            rows.removeView(row)
                            help.setText(R.string.phrase_help)
                        }
                    }
                })
                rows.addView(row)
            }
        }
        refresh()
        show(dialog)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (current !== dialog || !dialog.isShowing) return@setOnClickListener
            val target = Destination.entries.getOrNull(destination.selectedItemPosition - 1)
            when {
                target == null -> help.setText(R.string.phrase_destination)
                input.text.hasAmbiguousFormatting() || !saved.add(input.text.toString(), target) ->
                    help.setText(R.string.phrase_invalid)
                else -> {
                    input.text.clear()
                    destination.setSelection(0)
                    help.setText(R.string.phrase_saved)
                    refresh()
                }
            }
            pane.scrollTo(0, 0)
        }
    }

    fun date() {
        val today = LocalDate.now()
        val dialog = DatePickerDialog(activity, null, today.year, today.monthValue - 1, today.dayOfMonth)
        dialog.setOnDateSetListener { _, year, month, day ->
            if (current !== dialog || !dialog.isShowing) return@setOnDateSetListener
            val date = LocalDate.of(year, month + 1, day)
            dismiss()
            submit(if (zh) "打开日历 $date" else "Open calendar on $date")
        }
        show(dialog)
    }

    fun place() = argument(false)
    fun timer() = argument(true)

    private fun argument(timer: Boolean) {
        val content = column()
        val input = field(if (timer) R.string.duration else R.string.place, R.id.argument)
        content.addView(input)
        // A floating EditText error can cover Preview and Cancel on Android 8.
        val message = TextView(activity).apply {
            id = R.id.argument_error
            setText(if (timer) R.string.duration_error else R.string.place_error)
            setTextColor(activity.getColor(R.color.pip_night_rose))
            setPadding(dp(4), dp(4), dp(4), dp(8))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        content.addView(message)
        input.setAccessibilityDelegate(object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                if (message.visibility == View.VISIBLE) {
                    info.isContentInvalid = true
                    info.error = message.text
                }
            }
        })
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                message.visibility = View.GONE
            }
        })
        val units = Spinner(activity)
        if (timer) {
            // Request a keypad without stripping punctuation from pasted text.
            input.setRawInputType(InputType.TYPE_CLASS_NUMBER)
            val labels = listOf(R.string.seconds, R.string.minutes, R.string.hours).map(activity::getString)
            units.adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, labels)
            units.setSelection(1)
            content.addView(units, MATCH_PARENT, dp(54))
            content.addView(TextView(activity).apply { setText(R.string.timer_disclosure) })
        }
        val dialog = AlertDialog.Builder(activity).setTitle(if (timer) R.string.timer else R.string.map)
            .setView(ScrollView(activity).apply { addView(content) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.preview, null).create()
        fun accept() {
            if (current !== dialog || !dialog.isShowing) return
            val value = input.text.toString().trim()
            val text = if (timer) {
                val unit = units.selectedItemPosition
                if (zh) "倒计时$value" + listOf("秒", "分钟", "小时")[unit]
                else "Set a timer for $value " + listOf("seconds", "minutes", "hours")[unit]
            } else if (zh) "在地图上搜索$value" else "Search maps for $value"
            val parsed = if (input.text.hasAmbiguousFormatting()) null else parseCommand(text)
            val valid = if (timer) value.all { it in '0'..'9' } && parsed is Command.Timer else
                parsed is Command.Launch && (parsed.destination as? MapSearch)?.place == value
            if (valid) {
                dismiss()
                submit(text)
            } else {
                message.visibility = View.VISIBLE
            }
        }
        show(dialog)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { accept() }
        input.onEditorSubmit(EditorInfo.IME_ACTION_DONE, ::accept)
    }

    fun languageName(language: SpeechLanguage = VoicePreference.language) = when (language) {
        SpeechLanguage.DEVICE -> activity.getString(R.string.voice_default)
        SpeechLanguage.ENGLISH -> "English (US)"
        SpeechLanguage.MANDARIN -> "普通话"
        else -> requireNotNull(language.tag)
    }

    fun language(available: Boolean, changed: () -> Unit) {
        val quick = listOf(
            SpeechLanguage.DEVICE, SpeechLanguage.ENGLISH, SpeechLanguage.MANDARIN, VoicePreference.language
        ).distinct()
        val names = quick.map(::languageName).toTypedArray()
        val title = TextView(activity).apply {
            setText(if (available) R.string.voice_available else R.string.voice_absent)
            textSize = 16f
            setPadding(dp(24), dp(20), dp(24), dp(12))
        }
        show(AlertDialog.Builder(activity).setCustomTitle(title)
            .setSingleChoiceItems(names, quick.indexOf(VoicePreference.language)) { dialog, index ->
                if (current !== dialog || current?.isShowing != true) return@setSingleChoiceItems
                VoicePreference.language = quick[index]
                dismiss()
                changed()
            }.setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.voice_more) { dialog, _ ->
                if (current === dialog && current?.isShowing == true) moreLanguages(available, changed)
            }.create())
    }

    private fun moreLanguages(available: Boolean, changed: () -> Unit) {
        val muted = activity.getColor(R.color.pip_night_muted)
        val query = field(R.string.voice_code_hint, R.id.speech_code).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            filters = arrayOf(InputFilter.LengthFilter(128))
        }
        val hint = TextView(activity).apply {
            setPadding(dp(4), dp(4), dp(4), dp(8))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        var matches = emptyList<SpeechChoice>()
        val choices = object : BaseAdapter() {
            override fun getCount() = matches.size
            override fun getItem(position: Int) = matches[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
                val row = recycled as? TextView ?: TextView(activity).apply {
                    id = R.id.speech_row
                    minHeight = dp(64)
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    setPadding(dp(4), dp(9), dp(4), dp(9))
                    setTextColor(Color.WHITE)
                    textSize = 17f
                }
                val choice = getItem(position)
                row.tag = choice
                val tag = choice.language.tag
                val detail = if (choice.nativeName == choice.localName) tag else "${choice.nativeName} · $tag"
                row.text = SpannableString("${choice.localName}\n$detail").apply {
                    val start = choice.localName.length + 1
                    setSpan(RelativeSizeSpan(0.82f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(ForegroundColorSpan(muted), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                return row
            }
        }
        val list = ListView(activity).apply {
            isSaveEnabled = false
            adapter = choices
        }
        val content = column().apply {
            addView(query)
            addView(hint)
            addView(list, LinearLayout.LayoutParams(MATCH_PARENT, dp(320), 1f))
        }
        val dialog = AlertDialog.Builder(activity).setTitle(R.string.voice_language)
            .setView(content)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.voice_use_code, null).create()

        var languages = emptyList<SpeechChoice>()
        var status = R.string.voice_loading
        var invalid = false
        fun refresh() {
            val term = query.text.toString().trim()
            matches = languages.filter { it.matches(term) }
            choices.notifyDataSetChanged()
            list.setSelection(0)
            hint.setTextColor(if (invalid) activity.getColor(R.color.pip_night_rose) else muted)
            hint.setText(when {
                invalid -> R.string.voice_code_error
                choices.isEmpty && languages.isNotEmpty() -> R.string.voice_no_match
                else -> status
            })
        }
        fun select(language: SpeechLanguage?) {
            if (current !== dialog || !dialog.isShowing) return
            if (language == null) {
                invalid = true
                refresh()
                return
            }
            VoicePreference.language = language
            dismiss()
            changed()
        }
        fun enterCode() = select(SpeechLanguage.parse(query.text.toString()))
        query.onEditorSubmit(EditorInfo.IME_ACTION_DONE, ::enterCode)
        query.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                invalid = false
                refresh()
            }
        })
        list.setOnItemClickListener { _, row, index, _ ->
            val choice = matches.getOrNull(index) ?: return@setOnItemClickListener
            if (row.tag === choice) select(choice.language)
        }
        var cancelCheck: () -> Unit = {}
        refresh()
        show(dialog) { cancelCheck() }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { enterCode() }

        val displayLocale = activity.resources.configuration.locales[0]
        fun load(tags: List<String>?) {
            if (current !== dialog || !dialog.isShowing) return
            thread(name = "Speech languages") {
                val packs = speechChoices(tags.orEmpty(), displayLocale)
                val rows = packs.ifEmpty {
                    speechChoices(Locale.getAvailableLocales().map(Locale::toLanguageTag), displayLocale)
                }
                activity.runOnUiThread {
                    if (current !== dialog || !dialog.isShowing) return@runOnUiThread
                    status = when {
                        !available -> R.string.voice_absent
                        packs.isNotEmpty() -> R.string.voice_installed
                        tags == null -> R.string.voice_unverified
                        else -> R.string.voice_no_packs
                    }
                    languages = rows
                    refresh()
                }
            }
        }
        if (available) cancelCheck = checkSpeechPacks(activity, ::load) else load(null)
    }
}
