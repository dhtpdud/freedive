package dev.freedive

import java.time.LocalDate
import java.time.format.DateTimeParseException

sealed interface PhoneTask {
    val title: String
}

enum class Destination(
    override val title: String,
    val chineseName: String,
    internal vararg val aliases: String
) : PhoneTask {
    WIFI("Wi-Fi settings", "无线网络设置", "wi-fi", "wifi", "wifi settings", "wi-fi设置", "wifi设置",
        "wi-fi 设置", "wifi 设置", "无线局域网设置"),
    BLUETOOTH("Bluetooth settings", "蓝牙设置", "bluetooth", "蓝牙"),
    DISPLAY("Display settings", "显示设置"),
    SOUND("Sound settings", "声音设置"),
    BATTERY("Battery saver settings", "省电模式设置", "battery settings", "电池设置"),
    SETTINGS("Settings", "设置", "android settings", "system settings", "phone settings", "系统设置", "手机设置"),
    CAMERA("Camera", "相机", "照相机"),
    CALCULATOR("Calculator", "计算器"),
    MAPS("Maps", "地图"),
    BROWSER("Browser", "浏览器", "web browser", "网页浏览器"),
    ALARMS("Alarms", "闹钟", "clock", "alarm clock", "时钟"),
    CALENDAR("Calendar", "日历"),
    CONTACTS("Contacts", "联系人", "address book", "通讯录"),
    FILES("Files", "文件", "file manager", "文件管理器"),
    GALLERY("Gallery", "相册", "photos", "photo gallery", "图库"),
    MUSIC("Music", "音乐", "music player", "音乐播放器"),
    APPS("App settings", "应用设置", "apps settings", "manage apps", "应用管理"),
    NETWORK("Network settings", "网络设置", "wireless settings", "network and internet settings",
        "网络和互联网设置", "网络与互联网设置"),
    STORAGE("Storage settings", "存储设置", "storage", "存储空间", "存储空间设置"),
    LANGUAGE("Language settings", "语言设置", "languages", "system language settings", "语言", "系统语言设置"),
    DATE_TIME("Date and time settings", "日期和时间设置", "date & time settings", "日期和时间"),
    ACCESSIBILITY("Accessibility settings", "无障碍设置", "accessibility", "辅助功能设置")
}

// Keep each name in the Korean vocabulary so an example always opens what it shows.
private val Destination.koreanName get() = when (this) {
    Destination.WIFI -> "Wi-Fi 설정"
    Destination.BLUETOOTH -> "블루투스 설정"
    Destination.DISPLAY -> "디스플레이 설정"
    Destination.SOUND -> "소리 설정"
    Destination.BATTERY -> "배터리 절약 설정"
    Destination.SETTINGS -> "설정"
    Destination.CAMERA -> "카메라"
    Destination.CALCULATOR -> "계산기"
    Destination.MAPS -> "지도"
    Destination.BROWSER -> "브라우저"
    Destination.ALARMS -> "알람"
    Destination.CALENDAR -> "캘린더"
    Destination.CONTACTS -> "연락처"
    Destination.FILES -> "파일 관리자"
    Destination.GALLERY -> "갤러리"
    Destination.MUSIC -> "음악 앱"
    Destination.APPS -> "앱 설정"
    Destination.NETWORK -> "네트워크 설정"
    Destination.STORAGE -> "저장공간 설정"
    Destination.LANGUAGE -> "언어 설정"
    Destination.DATE_TIME -> "날짜 및 시간 설정"
    Destination.ACCESSIBILITY -> "접근성 설정"
}

internal fun Destination.displayName(language: String) = when (language) {
    "zh" -> chineseName
    "ko" -> koreanName
    else -> title
}

internal fun Destination.example(language: String) = when (language) {
    "zh" -> "打开$chineseName"
    "ko" -> "$koreanName 열어 줘"
    else -> "Open $title"
}

data class MapSearch(val place: String) : PhoneTask {
    init {
        require(validPlace(place))
    }

    override val title = "Maps search for ‘$place’"
}

data class CalendarDay(val date: LocalDate) : PhoneTask {
    init {
        require(date.year in 1..9999)
    }

    override val title = "Calendar on $date"
}

private const val MAX_TIMER_SECONDS = 86_400

sealed interface Command {
    data class Open(val name: String) : Command
    data class Guide(val name: String) : Command
    data class Launch(val destination: PhoneTask) : Command
    data class Timer(val seconds: Int) : Command {
        init {
            require(seconds in 1..MAX_TIMER_SECONDS)
        }
    }
    data object FollowUp : Command
    data object Stop : Command
}

internal class ParsedRequest(val text: String) {
    val command = parseCommand(text)
}

private val destinations = buildMap {
    for (destination in Destination.entries) {
        put(destination.title.lowercase(), destination)
        put(destination.chineseName, destination)
        for (alias in destination.aliases) put(alias, destination)
    }
}

private val settingsPages = setOf(
    Destination.WIFI, Destination.BLUETOOTH, Destination.DISPLAY, Destination.SOUND, Destination.BATTERY,
    Destination.APPS, Destination.NETWORK, Destination.STORAGE, Destination.LANGUAGE, Destination.DATE_TIME,
    Destination.ACCESSIBILITY
)
internal val Destination.isSettingsPage get() = this == Destination.SETTINGS || this in settingsPages

private val article = Regex("""^(?:the|my) """)
private val settingsSection = Regex("""(.+) (?:section|page) in (?:android |system |phone )?settings""")
private val chineseSection = Regex("""(?:系统|手机)?设置(?:里|中)的?(.+)""")

private fun namedDestination(name: String): Destination? {
    destinations[name]?.let { return it }
    val target = name.replaceFirst(article, "")
    destinations[target]?.let { return it }
    val app = when {
        target.endsWith(" app") -> target.removeSuffix(" app")
        target.endsWith("应用") -> target.removeSuffix("应用")
        else -> null
    }
    if (app != null) return destinations[app]?.takeUnless { it in settingsPages }
    val english = settingsSection.matchEntire(target)?.groupValues?.get(1)
    val page = if (english != null) "$english settings"
        else chineseSection.matchEntire(target)?.groupValues?.get(1) ?: return null
    return destinations[page]?.takeIf { it in settingsPages }
}

// A label such as 请假记录 can start with 请.
private val politePrefix = Regex(
    """^(?:please +|can you +|could you +|请(?=打开|启动|找到|停$|停止$|取消$))""",
    RegexOption.IGNORE_CASE
)
private val openPrefixes = listOf("open ", "launch ", "打开")
private val guidePrefixes = listOf("where is ", "where's ", "find ", "show me ", "找到")
private val guideSuffixes = listOf("在哪里", "在哪")
private val followUps = setOf("open it", "open that", "打开它", "打开这个")
private val politeStarts = listOf("please", "can you", "could you", "请打开")

private fun commandPhrase(text: String) = text.trim().trimEnd('.', '!', '?', '。', '！', '？').trimEnd()
    .replaceFirst(politePrefix, "")

internal class GuideHint<T>(private val request: String, val target: T) {
    // Allow erasing the submitted question and typing a follow-up one key at a time.
    fun accepts(draft: String, composingFrom: Int): Boolean {
        if (draft.length > 120 || draft.any { it.isISOControl() }) return false
        if (request.startsWith(draft, ignoreCase = true) || startsFollowUp(draft)) return true
        // An IME can finish a word without another text change. Keep only possible follow-ups.
        if (composingFrom !in draft.indices) return false
        val pending = draft.substring(composingFrom).replace("'", "")
        if (pending.isEmpty()) return false
        val readings = when (draft.take(composingFrom).removePrefix("请")) {
            "" -> listOf("dakaita", "dakaizhege")
            "打" -> listOf("kaita", "kaizhege")
            "打开" -> listOf("ta", "zhege")
            "打开这" -> listOf("ge")
            else -> return false
        }
        return readings.any { it.startsWith(pending, true) ||
            (composingFrom == 0 && "qing$it".startsWith(pending, true)) }
    }

    private fun startsFollowUp(draft: String): Boolean {
        val phrase = commandPhrase(draft)
        return followUps.any { it.startsWith(phrase, ignoreCase = true) } ||
            politeStarts.any { it.startsWith(phrase, ignoreCase = true) }
    }
}

internal fun guideCommand(text: CharSequence): Command? {
    if (text.length !in 1..120) return null
    val request = text.toString()
    return if (isAppRequest(request)) null else parseCommand(request)
}

internal fun Command?.guideLabelName(): String? = when (this) {
    is Command.Guide -> name
    is Command.Open -> name
    else -> null
}

// These joined names each describe one Settings row.
internal val settingsLabels = setOf(
    "sound & vibration", "sound and vibration", "声音和振动", "显示设置",
    "network & internet", "network and internet", "网络和互联网",
    "date & time", "date and time", "日期和时间", "wi‑fi",
    "security & privacy", "security and privacy", "安全和隐私"
)

private val labelShape = Regex("""[\p{L}\p{N}][\p{L}\p{M}\p{N} ’'_-]{0,79}""")
internal val chineseStop = Regex("""请 *停|停止|停下|停(?=$|[\p{P}\s]|→|然后|接着)""")

private val extraInstruction = Regex(
    """\b(and|or|then|next|after|before|also|don't|don’t|not|no|never|except|without|""" +
        """ignore|open|launch|delete|send|cancel|stop)\b""" +
        """|然后|接着|再|以及|并|或者|不要|别|不|取消|忽略|打开|删除|发送"""
)

// Keep the requested label literal across apps.
internal fun requestedLabel(target: String): String? =
    target.takeIf { labelShape.matches(it) && !chineseStop.containsMatchIn(it) && !extraInstruction.containsMatchIn(it.lowercase()) }

private val mapForms = listOf(
    Regex("""search maps for (.+)""", RegexOption.IGNORE_CASE),
    Regex("""search for (.+) on maps""", RegexOption.IGNORE_CASE),
    Regex("""请?(?:在地图上搜索|地图搜索)(.+)""")
)
private fun mapPlace(phrase: String): String? {
    if (!phrase.startsWith("search ", ignoreCase = true) && "地图" !in phrase) return null
    return mapForms.firstNotNullOfOrNull { it.matchEntire(phrase)?.groupValues?.get(1)?.trim() }
}

internal fun isMapRequest(text: String) = text.length <= 256 &&
    mapPlace(text.trim().replaceFirst(politePrefix, "")) != null

private val mapInstruction = Regex(
    """\b(search|set|start|confirm|grant|call|pay|buy|share|navigate|tap|install)\b""" +
        """|\b(instead|rather +than|excluding|followed +by|plus|versus)\b""" +
        """|\b(as +well +as|along +with|together +with|in +addition +to)\b""" +
        """|\b(?:(?:forget(?: +about)?|scratch) +(?:it|that)|nevermind|changed +my +mind)""" +
        """(?: +(?:please|thanks|thank +you(?: +very +much)?))?$""" +
        """|(?:算了|改主意了?|撤销|撤回)吧?(?: *谢谢[你您]?)?$""" +
        """|\btimer +(?:for +)?(?:[0-9]+[- ]?|(?:[a-z]+[- ]){1,2})""" +
        """(?:seconds?|secs?|s|minutes?|mins?|m|hours?|hrs?|h)\b""" +
        """|[^a-z0-9](?:and|or)[^a-z0-9]|还有|还要|另外|外加|加上|计时器""" +
        """|搜索|设置|倒计时|确认|授权|拨打|付款|购买|分享|导航|点击|安装|或""" +
        """|\b(while|launching|opening|calling|sending|installing|deleting|sharing|buying)\b""" +
        """|之后|之前|随后|同时|顺便|启动|发消息|发短信|打电话|而非|改为|换成"""
)

// Limit internal 和平 to familiar names so a second place like 平安公园 stays visible.
private val placeWords = Regex("""颐和园|雍和宫|呼和浩特|共和|和[睦谐]|和平(?=区|路|街|里|桥|公园|广场|饭店|$)""")
private val joinedPlaces = Regex(
    """ [和与跟]|[和与跟] |[a-zA-Z0-9][和与跟][a-zA-Z0-9]|.{2}[和与跟].{2}"""
)

private fun validPlace(place: String) = requestedLabel(place) != null &&
    place.any { it.isLetter() } && place.last().isLetterOrDigit() &&
    '_' !in place && !mapInstruction.containsMatchIn(place.lowercase()) &&
    !joinedPlaces.containsMatchIn(placeWords.replace(place) { it.value.replace('和', '_') })

private val calendarPrefix = Regex(
    """^(?:(?:the )?calendar(?: (?:on|for))? |日历 *)""",
    RegexOption.IGNORE_CASE
)
private val isoDate = Regex("""[0-9]{4}-[0-9]{2}-[0-9]{2}""")

private fun calendarRequest(value: String): Command.Launch? {
    if (!isoDate.matches(value)) return null
    val day = try {
        LocalDate.parse(value)
    } catch (_: DateTimeParseException) {
        return null
    }
    return if (day.year == 0) null else Command.Launch(CalendarDay(day))
}

internal val numberWords by lazy(::buildNumberWords)

private fun buildNumberWords() = buildMap {
    val small = ("zero one two three four five six seven eight nine ten eleven twelve thirteen " +
        "fourteen fifteen sixteen seventeen eighteen nineteen").split(' ')
    val tens = "twenty thirty forty fifty sixty seventy eighty ninety".split(' ')
    val digits = "零一二三四五六七八九"
    for (n in 0..99) {
        val ones = n % 10
        val english = if (n < 20) small[n] else tens[n / 10 - 2] + if (ones == 0) "" else " ${small[ones]}"
        val chinese = when {
            n < 10 -> digits[n].toString()
            n < 20 -> "十"
            else -> "${digits[n / 10]}十"
        } + if (n >= 10 && ones != 0) digits[ones].toString() else ""
        put(english, n.toString())
        put(chinese, n.toString())
    }
    put("两", "2")
    put("one hundred", "100")
    put("一百", "100")
}

private const val QUANTITY = "[1-9][0-9]{0,4}"
private const val SPOKEN_QUANTITY = "[a-z]+(?:[- ][a-z]+)?(?=[- ])"
private const val DURATION = "($QUANTITY|$SPOKEN_QUANTITY)[- ]?(seconds?|secs?|s|minutes?|mins?|m|hours?|hrs?|h)"
private const val CHINESE_DURATION = "($QUANTITY|[一二两三四五六七八九十百]{1,3}) *(秒钟?|分钟?|小时)"
private val timerForms by lazy {
    listOf(
        Regex("(?:(?:set|start) (?:a )?)?timer (?:for )?(?:(half an hour)|$DURATION)"),
        Regex("(?:set|start) (?:a )?(?:(half[- ]hour)|$DURATION) timer"),
        Regex("请?(?:开始|设置)?倒计时 *(?:(半个?小时)|$CHINESE_DURATION)"),
        // Keep 一个 away from 半小时. 一个半小时 can mean 90 minutes.
        Regex("请?(?:设置?|开始)(?: *(半个?小时)|(?:一个)? *$CHINESE_DURATION) *的?(?:倒计时|计时器)")
    )
}

private fun timerRequest(phrase: String): Command.Timer? {
    if ("timer" !in phrase && "计时" !in phrase) return null
    val match = timerForms.firstNotNullOfOrNull { it.matchEntire(phrase) } ?: return null
    val (halfHour, amount, unit) = match.destructured
    if (halfHour.isNotEmpty()) return Command.Timer(30 * 60)
    val count = amount.toIntOrNull() ?: numberWords[amount.replace('-', ' ')]?.toInt() ?: return null
    val scale = when (unit.first()) {
        'h', '小' -> 3600
        'm', '分' -> 60
        's', '秒' -> 1
        else -> return null
    }
    val seconds = count * scale
    return if (seconds in 1..MAX_TIMER_SECONDS) Command.Timer(seconds) else null
}

fun parseCommand(text: String): Command? {
    if (text.length > 256 || text.any { it.isISOControl() }) return null
    val phrase = commandPhrase(text)
    val key = phrase.lowercase()
    when (key) {
        "stop", "cancel", "never mind", "停止", "取消", "停" -> return Command.Stop
        in followUps -> return Command.FollowUp
    }

    timerRequest(key)?.let { return it }
    mapPlace(phrase)?.let { place ->
        return if (validPlace(place)) Command.Launch(MapSearch(place)) else null
    }
    webSearch(phrase)?.let { return Command.Launch(it) }

    if (phrase.startsWith("启动")) {
        if (isAppRequest(text)) return null
        val app = namedDestination(key.removePrefix("启动").trim()) ?: return null
        return if (app in settingsPages) null else Command.Launch(app)
    }
    val prefix = openPrefixes.firstOrNull { phrase.startsWith(it, ignoreCase = true) }
    if (prefix != null) {
        val target = phrase.drop(prefix.length).trim()
        val name = target.lowercase()
        if (prefix == "打开" && isBareChineseToggle(name)) return null
        namedDestination(name)?.let { return Command.Launch(it) }
        calendarPrefix.find(target)?.let { return calendarRequest(target.drop(it.value.length).trim()) }
        return requestedLabel(target)?.let { Command.Open(it) }
    }

    val label = guidePrefixes.firstOrNull { phrase.startsWith(it, ignoreCase = true) }
        ?.let { phrase.drop(it.length) }
        ?: guideSuffixes.firstOrNull { phrase.endsWith(it) }
            ?.let { phrase.dropLast(it.length).removePrefix("请问") }
        ?: return multilingualCommand(text)
    val name = label.trim()
    if (name.lowercase() in settingsLabels) return Command.Guide(name)
    return requestedLabel(name)?.let { Command.Guide(it) }
}
