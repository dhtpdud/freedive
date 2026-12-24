package dev.freedive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalizedRiskTest {
    private fun screen(label: String) = ControlScreen("dev.example", 1, listOf(
        ControlTarget(label, ControlNode("0", 1, "Button", null, null), 0, 0, 100, 60, clickable = true)
    ))

    @Test fun translatedActionsStayManualEvenInAReviewedPlan() {
        val labels = listOf(
            "Delete", "发送", "Pagar", "Supprimer", "Senden", "購入",
            "إرسال", "মুছুন", "Zaplatit", "Διαγραφή", "پرداخت", "Lähetä", "Tanggalin",
            "תשלום", "भेजें", "Hapus", "Elimina", "보내기", "주문하기", "15,000원 송금", "이체하기", "모두 동의합니다", "로그인", "회원 가입", "확인", "पाठवा", "Bayar", "Usuń", "Excluir",
            "Trimite", "Удалить", "Betala", "Tuma", "நீக்கு", "ชำระเงิน", "Sil", "Надіслати", "حذف", "Gửi"
        )
        for (label in labels) {
            val ui = screen(label)
            assertEquals(label, Decision.MANUAL, ui.decision(ControlStep.Tap(label), false, true))
            assertEquals(label, Decision.MANUAL, ui.decision(ControlStep.Tap(label), true, false))
            assertEquals(label, Decision.MANUAL, ui.decision(ControlStep.TapAt(5, 5), false, true))
            assertTrue(label, ui.shareableLabels().isEmpty())
        }
    }

    @Test fun localCommandsUseTheLiveLabel() {
        for ((goal, label) in listOf(
            "Tocca “Elimina”" to "Elimina",
            "Нажми на “Удалить”" to "Удалить",
            "Toque em “Excluir conta”" to "Excluir conta",
            "Tap “PAGA ORA”" to "PAGA ORA"
        )) {
            val step = requireNotNull(controlSteps(goal)).single()
            assertEquals(goal, Decision.MANUAL, screen(label).decision(step, false, true))
        }
    }

    @Test fun credentialLabelsAndGoalsAreRefusedBeforeAnyModelRequest() {
        val labels = listOf(
            "Verification code", "验证码", "Código de verificación", "Code de vérification",
            "Bestätigungscode", "認証コード", "كلمة المرور", "যাচাইকরণ কোড", "Heslo", "Κωδικός πρόσβασης",
            "رمز عبور", "Vahvistuskoodi", "Kontrasenya", "קוד אימות", "पासवर्ड", "Kode verifikasi",
            "Codice di verifica", "인증번호", "계좌 번호", "주민등록번호", "पडताळणी कोड", "Kata laluan", "Hasło", "Senha", "Parolă",
            "Пароль", "Lösenord", "Nenosiri", "கடவுச்சொல்", "รหัสผ่าน", "Şifre", "Код підтвердження",
            "تصدیقی کوڈ", "Mã xác minh", "Código de verificação", "Код подтверждения"
        )
        for (label in labels) {
            assertNull(label, controlLabel(label))
            assertEquals(label, PlannerError.REFUSED, plannerInputError("Tap Search", listOf("Search", label)))
            val goal = "Type “Blue” into “$label”"
            assertEquals(label, PlannerError.REFUSED, plannerInputError(goal, listOf("Search")))
            assertEquals(label, PlannerError.REFUSED, plannerInputError(goal, emptyList()))
        }
    }

    @Test fun ordinaryLabelsAndWordsWithSimilarSpellingsStayAvailable() {
        for (label in listOf("Silver", "Buscar", "Notebook", "Silence", "Desenhar", "Buscar música", "Поиск", "주문 내역", "예약 조회", "동의어 사전", "확인할 메모")) {
            val ui = screen(label)
            assertEquals(listOf(label), ui.shareableLabels())
            assertEquals(label, Decision.REVIEW, ui.decision(ControlStep.Tap(label), true, false))
        }
        assertEquals(Decision.DIRECT, screen("Search").decision(ControlStep.Tap("Search"), false, true))
        assertNull(plannerInputError("Tocca “Cerca”", listOf("Cerca")))
    }
}
