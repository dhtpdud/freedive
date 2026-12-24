# Command languages

You can open a supported Android destination or stop a task in 32 languages using fixed phrases. The table adds 30 languages to English and Chinese. [Freedive Control](control-languages.md) also understands selected screen commands in these languages.

## Find a phrase

Open **Browse commands** in Typed, Assist or Control. Search for an app or settings page in any listed language. Try `cámara`, `電卓` or `калькулятор`. After at least two characters, the catalog can show a translated command such as `abre la cámara`. Selecting it opens a preview. Check the destination or tap **Stop**.

The interface uses English, Korean or Simplified Chinese. On Android 13 or later, you can choose one under **App info › Language**. Speech is separate. In Assist or Control, open **Speech language** and choose a locale or enter its language tag. Recognition requires a matching on-device engine and language pack. Some listed languages may be unavailable for speech recognition.

## Teach a phrase

For a language or dialect outside these patterns, open **Browse commands → My phrases**. Enter a short phrase, choose one of the 22 destinations and tap **Save**. For example, map `Ireki pantailaren ezarpenak` to **Display settings**. Close the dialog and try the same wording on the home screen. It will ask you to confirm the destination even with direct requests enabled. Tap **Stop** or edit the text to cancel.

- This is an exact shortcut. Use the same case and punctuation. Canonically equivalent Unicode characters match. You can use letters and marks from different scripts, numbers, spaces and common punctuation within 96 UTF-16 units.
- Built-in commands and duplicate phrases are reserved. A spoken phrase needs an on-device recognizer that returns that wording. Only a final transcript can produce a preview.
- The phrase and its destination are saved in the private storage of the app where you entered them. Typed, Assist and Control keep separate lists. Avoid sensitive text. Use **Remove** in **My phrases** to forget an entry. The apps exclude preferences from Android backup and device transfer.

## Open or stop

Type one complete phrase. The examples below are covered by [parser tests](../src/test/kotlin/dev/freedive/MultilingualRequestsTest.kt).

| Language | Camera | Wi-Fi settings | Stop |
| --- | --- | --- | --- |
| Arabic | افتح الكاميرا | افتح إعدادات الواي فاي | توقف |
| Bengali | ক্যামেরা খোলো | ওয়াইফাই সেটিংস খুলুন | থামো |
| Czech | Otevři fotoaparát | Otevři nastavení Wi-Fi | Zastav |
| German | Öffne die Kamera | Öffne die WLAN-Einstellungen | Abbrechen |
| Greek | Άνοιξε την κάμερα | Άνοιξε τις ρυθμίσεις Wi-Fi | Σταμάτα |
| Spanish | Abre la cámara | Abre los ajustes de Wi-Fi | Detente |
| Persian | دوربین را باز کن | تنظیمات وای فای را باز کن | توقف |
| Finnish | Avaa kamera | Avaa Wi-Fi-asetukset | Peruuta |
| Filipino | Buksan ang camera | Buksan ang mga setting ng Wi-Fi | Itigil |
| French | Ouvre l’appareil photo | Ouvre les paramètres Wi-Fi | Arrête |
| Hebrew | פתח את המצלמה | פתח את הגדרות ה-Wi-Fi | עצור |
| Hindi | कैमरा खोलो | वाई-फ़ाई सेटिंग्स खोलें | रुको |
| Indonesian | Buka kamera | Buka pengaturan Wi-Fi | Batalkan |
| Italian | Apri la fotocamera | Apri le impostazioni Wi-Fi | Annulla |
| Japanese | カメラを開いて | Wi-Fi設定を開いてください | 停止して |
| Korean | 카메라를 열어 줘 | Wi-Fi 설정을 열어 | 멈춰 |
| Marathi | कॅमेरा उघड | वायफाय सेटिंग्ज उघडा | थांब |
| Malay | Buka kamera | Buka tetapan Wi-Fi | Batal |
| Polish | Otwórz aparat | Otwórz ustawienia Wi-Fi | Anuluj |
| Portuguese | Abra a câmera | Abra as configurações de Wi-Fi | Cancelar |
| Romanian | Deschide camera | Deschide setările Wi-Fi | Oprește |
| Russian | Открой камеру | Открой настройки Wi-Fi | Отмена |
| Swedish | Öppna kameran | Öppna Wi-Fi-inställningar | Avbryt |
| Swahili | Fungua kamera | Fungua mipangilio ya Wi-Fi | Acha |
| Tamil | கேமராவைத் திற | வைஃபை அமைப்புகளைத் திற | நிறுத்து |
| Thai | เปิดกล้อง | เปิดการตั้งค่า Wi-Fi | หยุด |
| Turkish | Kamerayı aç | Wi-Fi ayarlarını aç | Dur |
| Ukrainian | Відкрий камеру | Відкрий налаштування Wi-Fi | Зупинись |
| Urdu | کیمرہ کھولو | وائی فائی کی ترتیبات کھولیں | رکو |
| Vietnamese | Mở máy ảnh | Mở cài đặt Wi-Fi | Dừng lại |

## What opens

Each language has phrases for 22 [destinations](../src/main/kotlin/dev/freedive/MultilingualRequests.kt). Android must have an app or settings page that can handle the request. Files requires Android 10 or later.

- Apps include Camera, Calculator, Maps, Browser, Alarms, Calendar, Contacts, Files, Gallery and Music.
- Settings pages include the main Settings screen, Wi-Fi, Bluetooth, Display, Sound, Battery Saver, Apps, Network, Storage, Language, Date and Time, and Accessibility.

Control also opens another installed app by its full name in English, Korean or Chinese, as in “Open Tides” or `파도톡 켜 줘`. Longer tasks, such as a search inside an app, need a connected model with **Agent mode** and **Quick navigation** on.

Opening a settings page leaves the setting unchanged. Opening Camera leaves taking a photo to you.

With direct requests enabled, an exact command can open a destination immediately. Some questions, such as `¿Puedes abrir la cámara?` or `Wo finde ich die Anzeigeeinstellungen?`, produce a suggestion to review. Question forms cover a smaller set of languages. See [the vocabulary](../src/main/kotlin/dev/freedive/MultilingualRequests.kt) for the current list.

The matcher accepts listed phrases with common variations in capitalization, spacing and final punctuation. It keeps accents and matches the whole request. For example, “No abras la cámara” and “Abre la cámara y el navegador” do not launch Camera. These phrases cover a limited vocabulary. This matcher cannot translate arbitrary app names, plan tasks or interpret additional instructions.
