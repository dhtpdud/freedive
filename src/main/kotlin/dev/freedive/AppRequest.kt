package dev.freedive

internal data class LaunchableApp(
    val label: String,
    val packageName: String,
    val className: String,
    val versionCode: Long,
    val lastUpdateTime: Long,
    val uid: Int
) {
    fun isCurrent(entries: List<LaunchableApp>): Boolean = resolveApp(label, entries) == this
}

// Reserve malformed requests too so they cannot become an App settings handoff.
private val appPrefix = Regex(
    """^(?:(?:(?:please|can you|could you) +)?launch[\s\p{Z}]+app(?![a-z0-9])|请?启动应用)""",
    RegexOption.IGNORE_CASE
)
private val appRequest = Regex(
    """(?:(?:please )?launch app +|请?启动应用 *)(.+?)[.!?。！？]?""",
    RegexOption.IGNORE_CASE
)
private val reserved = setOf(
    "tide", "reef", "潮汐", "珊瑚礁", "freedive tools", "freedive", "freedive assist", "freedive assistant",
    "freedive 助手", "freedive control", "freedive 控制"
)
private const val APP_WORD = "[A-Za-z0-9\\u3400-\\u9fff\\uac00-\\ud7a3]+"
private val appName = Regex("$APP_WORD(?:[ '’-]$APP_WORD)*")
private val instruction = Regex(
    """(?:^|[^a-z0-9])(?:and|or|also|then|next|before|after|except|without|don't|don’t|no|not|never|""" +
        """as well as|along with|together with|followed by|""" +
        """ignore|launch|open|delete|send|install|uninstall|allow|grant|approve|confirm|cancel|stop|tap|click|execute)(?:$|[^a-z0-9])""" +
        """|(?:^|[^a-z0-9])timer (?:for )?(?:[0-9]|[a-z]+(?:[- ][a-z]+)?[- ]""" +
        """(?:seconds?|secs?|minutes?|mins?|hours?|hrs?)(?![a-z0-9]))""" +
        """|设置?(?:一个)? *(?:[0-9一二两三四五六七八九十百]+|半个?) *(?:秒钟?|分钟?|小时) *的?计时器""" +
        """|(?:^|[^a-z0-9])(?:start|set|buy|pay|call|share|search|navigate|press)[^a-z0-9]""" +
        """| in (?:a |an )?(?:new )?(?:(?:private|incognito) )?(?:tab|window)\b""" +
        """| in (?:private|incognito)\b|\b(?:tab|window) (?:in|with|using) """ +
        """| (?:take|record|capture|shoot) (?:[a-z0-9-]+ )*(?:photo|picture|selfie|video|screenshot)s?\b""" +
        """|.(?:拍(?:一?张)?照|搜.)""" +
        """|[^a-z0-9]plus[^a-z0-9]|.(?:同时|随后|顺便|还有).""" +
        """|然后|接着|再|.[和与跟]|^[和与跟](?: |$)|或|以及|并|不要|别|不|忽略|启动|打开|删除|发送|安装|授权|确认|取消|点击""" +
        """|开始|倒计时|拨打|付款|购买|分享|搜索|导航|允许|卸载""" +
        """|그리고|말고|에서 |(?:열|켜|하|지우|보내)고 |삭제|전송|보내|설치|허용|승인|취소|결제|구매|송금"""
)

// Keep the whole label. Never remove hidden characters or accept a partial name.
internal fun validAppName(label: String): Boolean {
    if (label.length !in 1..80 || !appName.matches(label)) return false
    val key = label.lowercase()
    return key !in reserved && !chineseStop.containsMatchIn(key) && !instruction.containsMatchIn(key)
}

internal fun eligibleApp(label: String, packageName: String): Boolean =
    packageName != "dev.freedive" && packageName != "dev.freedive.assistant" &&
        packageName != "dev.freedive.control" && packageName != "android" && validAppName(label)

internal fun isAppRequest(text: String): Boolean = appPrefix.containsMatchIn(text.trimStart())

internal fun requestedApp(text: String): String? {
    if (text.length > 128 || text.any { it.isISOControl() }) return null
    val match = appRequest.matchEntire(text.trim(' ')) ?: return null
    return match.groupValues[1].takeIf(::validAppName)
}

// A missing label may offer a lookup. It never identifies an installed target.
internal fun lookupSuggestion(command: Command.Open): String? {
    val name = command.name
    if (name.length < 2 || name.none { it.isLetter() } || !validAppName(name)) return null
    if (reserved.any { it.startsWith(name, ignoreCase = true) }) return null
    if (name.startsWith("app ", true) || name.startsWith("应用")) return null
    return name
}

internal fun resolveApp(name: String, entries: List<LaunchableApp>): LaunchableApp? {
    if (!validAppName(name)) return null
    return entries.asSequence()
        .filter { it.label.equals(name, ignoreCase = true) && eligibleApp(it.label, it.packageName) }
        .distinct()
        .singleOrNull()
}
