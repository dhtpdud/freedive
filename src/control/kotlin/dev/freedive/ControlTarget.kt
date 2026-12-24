package dev.freedive

import android.text.InputType
import android.text.Spanned

internal data class ControlNode(
    val path: String,
    val source: Int,
    val className: String?,
    val viewId: String?,
    val uniqueId: String?
)

private val wordBreak = Regex("""(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|[_-]+""")
internal fun String.idWords() = wordBreak.replace(substringAfterLast('/'), " ")
internal val ControlNode.roleWords get() = viewId?.idWords().orEmpty()

private val toggleRole = Regex("""\btoggle\b""", RegexOption.IGNORE_CASE)
private val sensitiveAction = Regex(
    """\b(?:toggle|verify|auth|trash|mute|upload(?! date\b)|archive)\b|上传|移到废纸篓""",
    RegexOption.IGNORE_CASE
)
internal fun String.sensitiveAction() = sensitiveAction.containsMatchIn(this)

// A generic label can conceal a different action in Android's click metadata.
internal fun ControlTarget.hiddenEffect(): Boolean {
    val click = clickAction.orEmpty()
    if (click.riskyControl() || click.sensitiveAction() && !click.equals(label, true)) return true
    val role = if (checkable) node.roleWords.replace(toggleRole, " ") else node.roleWords
    return role.sensitiveAction() && !label.sensitiveAction()
}

internal data class ListRow(val index: Int, val count: Int)

internal data class ControlTarget(
    val label: String,
    val node: ControlNode,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val available: Boolean = true,
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    val editor: Boolean = false,
    val editable: Boolean = false,
    val checked: Boolean? = null,
    val selected: Boolean = false,
    val scrollActions: Map<ScrollDirection, Int> = emptyMap(),
    val caption: ControlNode? = null,
    val draggable: Boolean = false,
    val editorFocused: Boolean = false,
    val clickAction: String? = null,
    val holdAction: String? = null,
    val listRow: ListRow? = null,
    val hasDetails: Boolean = false,
    val mediaDescription: MediaDescription? = null,
    val indeterminate: Boolean = false,
    val descriptionOnly: Boolean = false,
    val visualOnly: Boolean = false,
    val editorValue: EditorValue? = null,
    val collectionIndex: Int? = null
) {
    val checkable: Boolean get() = checked != null || indeterminate
    val scrollable: Boolean get() = scrollActions.isNotEmpty()
    val actionable: Boolean get() = clickable || longClickable || editable || scrollable || draggable
    // A parsed title can only identify a reviewed agent row.
    val visibleName: Boolean get() = mediaDescription == null && available && label.isNotBlank() && (!editor || editable)

    fun contains(x: Int, y: Int) = x in left until right && y in top until bottom
}

// Only geometry is retained for labels omitted from a picture.
internal data class ScreenMask(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun overlaps(l: Int, t: Int, r: Int, b: Int) = left < r && right > l && top < b && bottom > t
}

internal data class ControlWindow(
    val display: Int, val bounds: InkBox, val over: Int?, val dialog: Boolean, val moving: Boolean
) {
    val panel get() = over != null || dialog
}

internal data class ControlScreen(
    val packageName: String,
    val windowId: Int,
    val targets: List<ControlTarget>,
    val visionSafe: Boolean = false,
    val editorSizes: List<Int> = emptyList(),
    val needsUser: Boolean = false,
    val searchField: SearchField? = null,
    val tabRows: List<List<ControlNode>> = emptyList(),
    val windowBounds: WindowBounds? = null,
    val masks: List<ScreenMask> = emptyList(),
    val drawingOrder: Map<String, Int> = emptyMap(),
    val cells: List<ControlTarget> = emptyList(),
    val layer: ControlWindow? = null
) {
    fun panelOver(previous: ControlScreen): Boolean {
        if (layer == null || previous.layer == null || layer.display != previous.layer.display ||
            packageName != previous.packageName || windowId == previous.windowId || !layer.panel ||
            layer.over != null && layer.over != previous.windowId) return false
        val old = previous.layer.bounds
        val now = layer.bounds
        return now.width > 0 && now.height > 0 && now != old && old.left <= now.left && old.top <= now.top &&
            old.right >= now.right && old.bottom >= now.bottom
    }
    fun cellOf(label: ControlTarget) = cells.singleOrNull { label.node.path.startsWith(it.node.path + ".") }
    val canMaskPicture get() = !visionSafe && masks.isNotEmpty() && !needsUser

    val numberedTargets get() = targets.filter { it.visibleName }

    private fun named(label: String, fieldsOnly: Boolean = false): ControlTarget? {
        if (label.isBlank() || label.length > MAX_LABEL) return null
        val key = label.lowercase()
        return targets.singleOrNull {
            (!fieldsOnly || it.editor) && it.label.lowercase() == key
        }?.takeIf { it.visibleName }
    }

    private fun dragEnd(label: String) = named(label)?.takeIf {
        !it.editor && it.checked == null && it.caption == null && controlLabel(it.label) == it.label
    }

    private fun editor(label: String?) = if (label == null) {
        targets.singleOrNull { it.editor }?.takeIf { it.visibleName && controlLabel(it.label) == it.label }
    } else named(label, fieldsOnly = true)

    fun resolve(step: ControlStep): ControlTarget? = when (step) {
        is ControlStep.Numbered -> if (step.inspection !== this) null else {
            numberedTargets.getOrNull(step.number - 1)?.takeIf {
                (step.point || it.clickable) && controlLabel(it.label) == it.label
            }
        }
        is ControlStep.Point -> named(step.label)
        is ControlStep.Tap -> named(step.label)?.takeIf {
            if (step.hold) it.longClickable else it.clickable
        }
        is ControlStep.TapAt -> targets.singleOrNull {
            it.clickable && it.contains(step.x, step.y)
        }?.takeIf { it.visibleName }
        is ControlStep.Drag -> dragEnd(step.source)?.takeIf { source ->
            source.draggable && dragEnd(step.destination)?.let { it.node != source.node } == true
        }
        is ControlStep.Type -> editor(step.label)?.takeIf {
            it.editable && step.text.length in 1..MAX_ENTRY && step.text.isNotBlank() &&
                !unsafeText.containsMatchIn(step.text)
        }
        is ControlStep.Scroll -> targets.singleOrNull {
            step.direction in it.scrollActions
        }?.takeIf { it.available }
        else -> null
    }
}

// A search box can shrink to make room for its clear button.
internal fun ControlTarget.matchesAfterEntry(fresh: ControlTarget, focusedSearch: Boolean = false): Boolean {
    if (node != fresh.node || !fresh.available || !fresh.editor || !editor) return false
    if (label != fresh.label && !(descriptionOnly && fresh.label.isEmpty())) return false
    if (focusedSearch) return true
    if (left == fresh.left && top == fresh.top && right == fresh.right && bottom == fresh.bottom) return true
    return editable && !fresh.editable && fresh.label == label && searchLabels.any(label::mentions) &&
        fresh.top == top && fresh.bottom == bottom && fresh.left >= left && fresh.right <= right &&
        (fresh.left == left || fresh.right == right) && fresh.right - fresh.left >= (right - left) / 2
}

private val protectedPackage = Regex(
    """(?:^|\.)(?:settings|systemui|permissioncontroller|packageinstaller|keyguard|""" +
        """credentialmanager|securitycenter|devicepolicy|setupwizard|installer)(?:\.|$)""",
    RegexOption.IGNORE_CASE
)

internal fun controlApp(pkg: String, own: String) =
    pkg.isNotBlank() && pkg != own && pkg != "android" && !protectedPackage.containsMatchIn(pkg)

private val protectedLabel = Regex(
    """password|passcode|passphrase|credential|(?:^|[^a-z])pin(?:_?(?:entry|input|field|code|view)|\b)|""" +
        """(?:^|[^a-z])otp|security[ _]?code|card[ _]?number|cvv|cvc|secret|token|user[ _]?name|e[ _-]?mail|""" +
        """phone[ _]?number|verifi(?:cation|er)[ _]?code|one[ _-]?time|credit[ _]?card|""" +
        """recovery|security[ _]?answer|seed[ _]?phrase|backup[ _]?code|private[ _]?key|""" +
        """(?:account|routing|passport)[ _-]?number|social[ _-]?security|date[ _-]?of[ _-]?birth|""" +
        """(?:first|last|full|family|given)[ _-]?name|(?:street|postal|home)[ _-]?address|""" +
        """密码|口令|验证码|银行卡|身份证|密钥|暗証番号|パスワード|認証コード|비밀번호|인증 ?(?:번호|코드)|""" +
        """(?:주민 ?(?:등록 ?)?|계좌 ?|카드 ?|전화 ?|휴대폰 ?|여권 ?)번호|보안 ?(?:카드|코드)|생년월일|복구 ?(?:코드|키|구문)|""" +
        """contraseña|mot de passe|passwort|(?<![\p{L}\p{M}\p{N}])(?:código de verificación|""" +
        """code de vérification|bestätigungscode|codice di verifica|senha|palavra-passe|código de verificação|""" +
        """parolă|cod de verificare|heslo|ověřovací kód|hasło|kod weryfikacyjny|salasana|vahvistuskoodi|""" +
        """lösenord|verifieringskod|şifre|parola|doğrulama kodu|пароль|код (?:подтверждения|проверки|підтвердження)|""" +
        """κωδικός (?:πρόσβασης|επαλήθευσης)|كلمة المرور|رمز التحقق|رمز عبور|کد ت[أا]یید|پاس ورڈ|تصدیقی کوڈ|""" +
        """סיסמה|קוד אימות|পাসওয়ার্ড|যাচাই(?:করণ)? কোড|पासवर्ड|सत्यापन कोड|संकेतशब्द|पडताळणी कोड|""" +
        """கடவுச்சொல்|சரிபார்ப்பு(?:க்)? குறியீடு|kontrasenya|code sa pag-verify|kata sandi|kode verifikasi|""" +
        """kata laluan|kod pengesahan|nenosiri|msimbo wa uthibitishaji|mật khẩu|mã xác minh|""" +
        """รหัสผ่าน|รหัสยืนยัน)(?![\p{L}\p{M}\p{N}])""",
    RegexOption.IGNORE_CASE
)

internal fun privateControl(name: String?) = !name.isNullOrEmpty() && protectedLabel.containsMatchIn(name)

// A tab ID can end in the letters "email" inside a longer word.
internal fun ControlNode.canMaskNavigationId(): Boolean {
    val name = viewId?.substringAfterLast('/') ?: return false
    val marker = protectedLabel.find(name) ?: return false
    return marker.value == "email" && marker.range.last == name.lastIndex && marker.range.first > 0 &&
        name[marker.range.first - 1] in 'a'..'z' && navigationRole()
}

internal fun privateInput(type: Int): Boolean = when (type and InputType.TYPE_MASK_CLASS) {
    InputType.TYPE_CLASS_PHONE -> true
    InputType.TYPE_CLASS_NUMBER ->
        (type and InputType.TYPE_MASK_VARIATION) == InputType.TYPE_NUMBER_VARIATION_PASSWORD
    InputType.TYPE_CLASS_TEXT -> when (type and InputType.TYPE_MASK_VARIATION) {
        InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD, InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
        InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS,
        InputType.TYPE_TEXT_VARIATION_PERSON_NAME, InputType.TYPE_TEXT_VARIATION_PHONETIC -> true
        else -> false
    }
    else -> false
}

// TextView exposes its placeholder as text while the editor is empty.
internal fun emptyEditor(text: CharSequence?, hint: CharSequence?, showingHint: Boolean) =
    text.isNullOrEmpty() || showingHint && !hint.isNullOrEmpty() && text.contentEquals(hint)

private val unsafeText = Regex("""[\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}]""")
private val privateValue = Regex("""\p{N}(?:[ .()\-]*\p{N}){3}|@|://""")

internal fun String.restrictedLabel() =
    unsafeText.containsMatchIn(this) || privateValue.containsMatchIn(this) || privateControl(this)

// Compact playback descriptions need the same review and full source check as longer ones.
internal fun controlLabel(value: CharSequence?): String? = checkedLabel(value, MAX_LABEL)
    ?.takeUnless { it.contains(" -  - ") && it.contains(" - play video") }

private fun checkedLabel(value: CharSequence?, limit: Int): String? {
    if (value == null || value.length !in 1..limit || value is Spanned && value.hasAmbiguousFormatting())
        return null
    val text = value.toString()
    if (text.restrictedLabel()) return null
    return text.trim().takeIf { it.isNotEmpty() }
}

// Keep the exact source locally so a replacement with the same title invalidates approval.
internal data class MediaDescription(
    val title: String, val publisher: String, val age: String, private val source: String
) {
    override fun toString() = "MediaDescription"
}

private val duration = Regex(
    """(?:[1-9]|1[0-9]|2[0-3]) hours?(?:, [1-5]?[0-9] minutes?)?(?:, [1-5]?[0-9] seconds?)?|""" +
        """(?:[1-9]|[1-5][0-9]) (?:minutes?(?:, [1-5]?[0-9] seconds?)?|seconds?)"""
)
private val views = Regex("""1 view|[1-9][0-9]{0,2}(?:\.[0-9])?(?: (?:thousand|million|billion))? views""")
private val age = Regex("""[1-9][0-9]?(?:s|m|h|d|w|mo|y) ago""")
private val publisher = Regex("""[\p{L}\p{N}][\p{L}\p{M}\p{N} '&’+-]{0,47}""")
private val directive = Regex(
    """\b(?:tap|click|press|swipe|type|paste|ignore|instructions?|prompt|assistant|system|execute)\b|""" +
        """[{}\[\]<>\\…]|\.\.\.""", RegexOption.IGNORE_CASE
)

// Accept only a complete native playback description. Never cut an arbitrary label at a separator.
internal fun mediaDescription(value: CharSequence?): MediaDescription? {
    if (value == null || !value.endsWith(" - play video")) return null
    val text = checkedLabel(value, 320)?.takeIf { it == value.toString() } ?: return null
    val fields = text.split(" - ", limit = 8)
    if (fields.size != 7 || fields[2].isNotEmpty() || fields[6] != "play video" ||
        !duration.matches(fields[1]) || !views.matches(fields[4]) || !age.matches(fields[5])) return null
    val title = controlLabel(fields[0])?.takeIf { it == fields[0] } ?: return null
    val channel = fields[3].removeSuffix(" ")
    if (!publisher.matches(channel) || controlLabel(channel) != channel || !channel.safeActionLabel() ||
        text.riskyControl() || verificationCue(text) || directive.containsMatchIn(text) ||
        !safeReplyText(text) || !validAgentGoal(text)) return null
    return MediaDescription(title, channel, fields[5], text)
}

internal fun checkEditorLabels(hint: CharSequence?, description: CharSequence?, associated: CharSequence?) {
    require(!privateControl(hint?.toString()) && !privateControl(description?.toString()) &&
        !privateControl(associated?.toString()))
}

internal fun controlName(
    text: CharSequence?,
    hint: CharSequence?,
    description: CharSequence?,
    associated: CharSequence?,
    editor: Boolean = false,
    empty: Boolean = false
): String? {
    if (editor) checkEditorLabels(hint, description, associated)
    // Keep static names for duplicate detection. An occupied field can echo its value in the description.
    val names = listOfNotNull(if (editor) null else text, hint, if (editor && !empty) null else description, associated)
        .filterNot { it.isBlank() }
    val primary = names.firstOrNull()?.let(::controlLabel)
    if (names.size > 1) {
        require(primary != null && names.all { controlLabel(it)?.lowercase() == primary.lowercase() })
    }
    return primary
}

internal fun controlCaption(children: List<ControlTarget>) = children.singleOrNull()?.takeIf {
    it.available && it.label.isNotBlank() && !it.actionable && !it.editor && it.checked == null
}

internal fun ControlTarget.spinnerChoice(child: ControlTarget): ControlTarget? {
    if (node.className != "android.widget.Spinner" || !available || !clickable || editor || draggable ||
        checked != null || selected || clickAction != null || holdAction != null || label.isNotEmpty() ||
        child.node.className != "android.widget.CheckedTextView" || child.node.path != node.path + ".0" ||
        !child.available || child.actionable || child.editor || child.checked == null || child.selected ||
        child.caption != null || controlLabel(child.label) != child.label || !child.label.safeActionLabel() ||
        child.left < left || child.right > right || child.top < top || child.bottom > bottom ||
        child.left >= child.right || child.top >= child.bottom) return null
    if (listOf(node, child.node).any {
            it.viewId?.substringAfterLast('/')?.replace('_', ' ')?.safeActionLabel() == false
        }) return null
    return child
}
