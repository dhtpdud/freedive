package dev.freedive

internal enum class Decision { DIRECT, REVIEW, MANUAL, MISSING }

// Include combining marks in word boundaries so short verbs like "Sil" only match whole words.
private val consequential = Regex(
    """(?<![\p{L}\p{M}\p{N}])(?:delete|erase|remove|uninstall|install|confirm|approve|allow|grant|authorize|pay|buy|""" +
        """purchase|subscribe|transfer|order|checkout|send|submit|share|post|publish|call|dial|""" +
        """unlock|password|log in|sign in|sign up|accept|agree|reset|factory|continue|ok|yes|""" +
        """permitir|autorizar|aprobar|aceptar|confirmar|autoriser|permettre|approuver|accepter|confirmer|""" +
        """erlauben|zulassen|genehmigen|bestätigen|zustimmen|consenti|autorizza|conferma|""" +
        """eliminar|borrar|pagar|enviar|comprar|supprimer|envoyer|payer|acheter|löschen|senden|bezahlen|""" +
        """elimina|paga|invia|excluir|apagar|șterge|plătește|trimite|smazat|odstranit|zaplatit|odeslat|""" +
        """usuń|zapłać|wyślij|poista|maksa|lähetä|radera|ta bort|betala|skicka|sil|öde|gönder|""" +
        """удалить|оплатить|отправить|видалити|сплатити|надіслати|διαγραφή|πληρωμή|αποστολή|""" +
        """حذف|دفع|إرسال|ارسال|پرداخت|ادائیگی|بھیجیں|מחק|מחיקה|תשלום|שליחה|""" +
        """মুছুন|পেমেন্ট|পাঠান|हटाएं|हटाएँ|भुगतान|भेजें|हटवा|पैसे द्या|पाठवा|நீக்கு|பணம் செலுத்து|அனுப்பு|""" +
        """tanggalin|bayaran|ipadala|hapus|bayar|kirim|padam|hantar|futa|lipa|tuma|""" +
        """xóa|thanh toán|gửi|ลบ|ชำระเงิน|ส่ง)(?![\p{L}\p{M}\p{N}])""" +
        """|删除|移除|清空|卸载|安装|付款|支付|购买|转账|订阅|下单|确认|允许|授权|发送|发布|提交|同意|拨打|""" +
        """重置|解锁|登录|分享|削除|送信|購入|支払い|許可|送る|결제|구매|전송|삭제|보내기|""" +
        """(?:주문|송금|이체|출금|충전|예약|신청|구독|가입|탈퇴|해지|로그인|동의|허용|승인|공유|게시|제출|초기화|설치|통화|""" +
        """잠금 ?해제)(?=하|할|합|해|[^가-힣]|$)(?! ?(?:내역|목록|조회|상세|안내|방법))|""" +
        """^(?:확인|예|네|계속|계속하기)$""",
    RegexOption.IGNORE_CASE
)

internal fun consequentialControl(text: String) = consequential.containsMatchIn(text)

internal val searchLabels = setOf(
    "search", "find", "filter", "搜索", "查找", "筛选", "buscar", "rechercher", "suchen", "検索"
)
internal val navigationLabels = searchLabels + setOf("show more", "expand", "collapse", "show less", "展开", "收起")

internal fun ControlScreen.decision(step: ControlStep, model: Boolean, quick: Boolean): Decision {
    if (step == ControlStep.Stop) return Decision.DIRECT
    if (requiresPerson()) return Decision.MANUAL
    val allow = if (model || !quick) Decision.REVIEW else Decision.DIRECT
    when (step) {
        ControlStep.Stop, ControlStep.Inspect -> return Decision.DIRECT
        // A selection read uses its own observation path, never an actionable screen.
        is ControlStep.ReadSelection -> return Decision.MANUAL
        is ControlStep.ReadRow -> return if (model) Decision.MANUAL else Decision.DIRECT
        is ControlStep.Search, is ControlStep.ScrollUntil -> return Decision.MISSING
        is ControlStep.WaitFor -> return if (model) Decision.MANUAL else Decision.DIRECT
        is ControlStep.Open -> return if (model && step.destination !is Destination) Decision.MANUAL else allow
        ControlStep.Home, ControlStep.Recents -> return allow
        ControlStep.Back -> return Decision.REVIEW
        else -> Unit
    }
    val target = resolve(step) ?: return Decision.MISSING
    if (step.isPoint) return if (model) Decision.REVIEW else Decision.DIRECT
    val role = target.node.roleWords
    val targetDecision = if (target.checkable || target.caption != null || target.clickAction != null ||
        target.hasDetails || role.requestsChange()) Decision.REVIEW else allow
    if (step is ControlStep.Scroll) return targetDecision
    if (target.label.riskyControl() || role.riskyControl() || target.hiddenEffect()) return Decision.MANUAL
    return when (step) {
        is ControlStep.Drag -> if (model || privateControl(step.destination) ||
            consequential.containsMatchIn(step.destination)) Decision.MANUAL else Decision.REVIEW
        is ControlStep.Tap -> if (step.hold || target.label.lowercase() !in navigationLabels) Decision.REVIEW else targetDecision
        is ControlStep.Type -> when {
            privateControl(step.text) || model && step.label == null -> Decision.MANUAL
            step.label != null && target.label.lowercase() in searchLabels && controlLabel(step.text) != null ->
                when (val decision = step.text.searchDecision()) {
                    Decision.DIRECT -> if (step.text.isRelativeName()) Decision.REVIEW else targetDecision
                    else -> decision
                }
            else -> Decision.REVIEW
        }
        else -> Decision.REVIEW
    }
}

internal fun ControlScreen.sameApp(other: ControlScreen) =
    packageName == other.packageName && windowId == other.windowId

// A changing clock or counter is not proof that the preceding action worked.
internal fun ControlScreen.canContinue(step: ControlStep, next: ControlStep, after: ControlScreen): Boolean {
    if (!sameApp(after) || this == after) return false
    if (next is ControlStep.WaitFor) return true
    if (next is ControlStep.Search) return after.searchSteps(next, canOpen = false) != null
    if (next is ControlStep.ReadRow) {
        // A row already on screen, even beside a changed counter, is not a fresh result.
        val submit = searchButton(opening = false) ?: return false
        return step == ControlStep.Tap(submit.label) &&
            match(ControlStep.WaitFor(next.label)) == LabelMatch.ABSENT && after.readRow(next.label) != null
    }
    if (resolve(next) == null && after.resolve(next) != null) return true
    val target = resolve(step) ?: return false
    val current = after.targets.singleOrNull { it.node == target.node }
    if (step !is ControlStep.Scroll) {
        return current == null || current.checked != target.checked || current.selected != target.selected
    }
    if (current == null) return false
    if (current.scrollActions != target.scrollActions) return true
    val prefix = target.node.path + "."
    val rows = targets.filter { it.node.path.startsWith(prefix) }
    val moved = after.targets.filter { it.node.path.startsWith(prefix) }.associateBy { it.node }
    return rows.any {
        val visible = moved[it.node]
        visible == null || visible.left != it.left || visible.top != it.top || visible.available != it.available
    }
}

internal enum class LabelMatch { ABSENT, FOUND, UNAVAILABLE }

internal fun ControlScreen.match(step: ControlStep.WaitFor): LabelMatch {
    if (controlLabel(step.label) != step.label) return LabelMatch.UNAVAILABLE
    val key = step.label.lowercase()
    val matches = targets.filter { it.label.lowercase() == key }
    if (matches.isEmpty()) return LabelMatch.ABSENT
    val target = matches.singleOrNull() ?: return LabelMatch.UNAVAILABLE
    return if (target.available && !target.editor) LabelMatch.FOUND else LabelMatch.UNAVAILABLE
}

internal fun ControlScreen.shareableLabels(): List<String> {
    val counts = targets.groupingBy { it.label.lowercase() }.eachCount()
    return targets.filter { target ->
        target.available && target.actionable && !target.draggable && target.caption == null &&
            (!target.editor || target.editable) &&
            controlLabel(target.label) == target.label && counts[target.label.lowercase()] == 1 &&
            !consequential.containsMatchIn(target.label)
    }.map { it.label }.take(PLANNER_MAX_LABELS)
}

internal class VerifiedEntry(val target: ControlTarget, val text: String)

internal class ControlPlan(
    steps: List<ControlStep>,
    val model: Boolean,
    val quick: Boolean,
    val started: Long
) {
    val until = steps.singleOrNull() as? ControlStep.ScrollUntil
    var steps = steps.toList()
        private set
    var entries = emptyList<VerifiedEntry>()
        private set
    var position = 0
        private set
    private var submit: ControlTarget? = null
    val current get() = steps[position]
    val last get() = position == steps.lastIndex

    init {
        require(steps.validSequence(model))
        if (until != null) this.steps = List(MAX_STEPS) { ControlStep.Scroll(until.direction) }
    }

    fun prepareSearch(screen: ControlScreen): Boolean {
        // Suggestions can replace the form's button with a different "Find" after typing.
        if (current is ControlStep.Tap && submit != null) {
            val entry = entries.singleOrNull() ?: return false
            val row = steps.getOrNull(position + 1) as? ControlStep.ReadRow
            return screen.targets.singleOrNull { it.editor }?.node == entry.target.node &&
                screen.searchButton(opening = false) == submit &&
                (row == null || screen.match(ControlStep.WaitFor(row.label)) == LabelMatch.ABSENT)
        }
        val search = current as? ControlStep.Search ?: return true
        val form = screen.searchSteps(search, canOpen = position == 0) ?: return false
        if (form.last() is ControlStep.Tap) submit = screen.resolve(form.last()) ?: return false
        steps = steps.take(position) + form + steps.drop(position + 1)
        return true
    }

    fun valid(now: Long) = now - started in 0 until Session.LIFETIME_MS

    fun waitDeadline(now: Long) = minOf(started + Session.LIFETIME_MS, now + 5_000L)

    fun advance(before: ControlScreen) {
        check(!last)
        val step = current
        if (step is ControlStep.Type) {
            entries = entries + VerifiedEntry(checkNotNull(before.resolve(step)), step.text)
        }
        position++
    }
}
