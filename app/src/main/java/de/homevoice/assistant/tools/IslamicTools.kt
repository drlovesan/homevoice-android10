package de.homevoice.assistant.tools

import de.homevoice.assistant.radio.RadioPlayer
import de.homevoice.assistant.settings.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

private val PRAYERS = listOf("fajr", "dhuhr", "asr", "maghrib", "isha")
private val PRAYER_DISPLAY = mapOf(
    "fajr" to "Fajr", "dhuhr" to "Zuhr", "asr" to "Asr", "maghrib" to "Maghrib", "isha" to "Isha",
)

/** Reciter folder names under quranAudioBaseUrl (E:\Containers\quran\data\audio on the server). */
private val QURAN_RECITERS = listOf(
    "abbad", "abdulbasit_mujawwad", "abdulbasit_murattal", "ajamy", "akhdar", "alafasy", "ali_jaber",
    "ayyub", "basfar", "bukhatir", "dosari", "ghamdi", "hudhaify", "husary", "husary_mujawwad",
    "jibreel", "maher", "matroud", "minshawi_mujawwad", "minshawi_murattal", "mustafa_ismail",
    "qahtani", "qatami", "rifai", "shatri", "shuraim", "sudais", "tablawi",
)

/** Translation-audio folders are named tr_<language>_<narrator>; language+narrator together pick one. */
private val QURAN_TRANSLATIONS = listOf("en" to "rwwad", "en" to "walk", "ur" to "hashmi", "ur" to "qadri", "ur" to "shamshad")

/** Number of ayahs in each Surah, 1-114 (Kufic/Hafs count, 6,236 total - same as the mp3 library). */
private val SURAH_AYAH_COUNT = intArrayOf(
    7, 286, 200, 176, 120, 165, 206, 75, 129, 109,
    123, 111, 43, 52, 99, 128, 111, 110, 98, 135,
    112, 78, 118, 64, 77, 227, 93, 88, 69, 60,
    34, 30, 73, 54, 45, 83, 182, 88, 75, 85,
    54, 53, 89, 59, 37, 35, 38, 29, 18, 45,
    60, 49, 62, 55, 78, 96, 29, 22, 24, 13,
    14, 11, 11, 18, 12, 12, 30, 52, 52, 44,
    28, 28, 20, 56, 40, 31, 50, 40, 46, 42,
    29, 19, 36, 25, 22, 17, 19, 26, 30, 20,
    15, 21, 11, 8, 8, 19, 5, 8, 8, 11,
    11, 8, 3, 9, 5, 4, 7, 3, 6, 3,
    5, 4, 5, 6,
)

/** "SSSAAA" filename stem the audio library uses, e.g. surah 2 ayah 18 -> "002018". */
private fun ayahFileStem(surah: Int, ayah: Int) = "%03d%03d".format(surah, ayah)

/**
 * Calls the small "islamic.js" helper service on the home server (prayer times, Hijri date, Ramadan/
 * Eid/Hajj estimates) - see the server-side setup notes delivered with this change. All numbers are
 * computed there, never guessed by the model.
 */
class IslamicApiClient(private val http: OkHttpClient, private val settings: SettingsRepository) {
    private val json = Json { ignoreUnknownKeys = true }

    private suspend fun get(path: String, query: Map<String, String> = emptyMap()): JsonObject =
        withContext(Dispatchers.IO) {
            val base = settings.current.islamicApiUrl.trim().trimEnd('/')
            require(base.isNotEmpty()) {
                "Der Islamic-API-Dienst ist nicht eingerichtet (islamicApiUrl fehlt in den Einstellungen)"
            }
            val httpUrl = (base + path).toHttpUrlOrNull()
                ?: throw IllegalStateException("Ungültige islamicApiUrl: $base")
            val url = httpUrl.newBuilder().apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
            val request = Request.Builder().url(url).header("User-Agent", "ZaryabVA/0.1").build()
            val body = http.newCall(request).execute().use { r ->
                if (!r.isSuccessful) throw IOException("Islamic-API HTTP ${r.code}")
                r.body?.string().orEmpty()
            }
            json.parseToJsonElement(body) as? JsonObject ?: throw IOException("Unerwartete Antwort vom Islamic-API-Dienst")
        }

    suspend fun today(): JsonObject = get("/today")
    suspend fun prayer(name: String): JsonObject = get("/prayer/${name.lowercase()}")
    suspend fun convert(direction: String, date: String): JsonObject =
        get("/convert", mapOf("to" to direction, "date" to date))
    suspend fun events(): JsonObject = get("/events")
}

fun islamicTools(api: IslamicApiClient, radio: RadioPlayer, settings: SettingsRepository): List<ToolHandler> = listOf(
    ToolHandler(
        declaration(
            "get_prayer_times",
            "Liefert alle heutigen Gebetszeiten (Fajr, Dhuhr/Zuhr, Asr, Maghrib, Isha), das heutige " +
                "Hijri-Datum und das nächste Gebet mit verbleibender Zeit. Für Fragen wie 'wann ist Asr', " +
                "'wie spät ist es noch bis Asr' oder 'welches Gebet kommt als nächstes' immer dieses Tool " +
                "verwenden, niemals selbst rechnen.",
        )
    ) {
        buildJsonObject { put("today", api.today()) }
    },
    ToolHandler(
        declaration(
            "time_until_prayer",
            "Verbleibende Zeit bis zu einem bestimmten Gebet (Stunden/Minuten) und dessen Uhrzeit heute.",
            mapOf("prayer" to ("STRING" to "fajr, dhuhr, asr, maghrib oder isha")),
            required = listOf("prayer"),
        )
    ) { args ->
        val prayer = args.string("prayer")?.lowercase()?.trim()
        require(prayer in PRAYERS) { "prayer muss fajr, dhuhr, asr, maghrib oder isha sein" }
        buildJsonObject { put("prayer", api.prayer(prayer!!)) }
    },
    ToolHandler(
        declaration(
            "convert_date",
            "Wandelt ein Datum zwischen gregorianischem und Hijri-Kalender um. direction='to_hijri' " +
                "erwartet date im Format YYYY-MM-DD, direction='to_gregorian' erwartet date im Format " +
                "DD-MM-YYYY (Hijri, z.B. 15-09-1448).",
            mapOf(
                "direction" to ("STRING" to "to_hijri oder to_gregorian"),
                "date" to ("STRING" to "Datum im passenden Format, siehe Beschreibung"),
            ),
            required = listOf("direction", "date"),
        )
    ) { args ->
        val direction = args.string("direction")?.trim().orEmpty()
        require(direction in setOf("to_hijri", "to_gregorian")) { "direction muss to_hijri oder to_gregorian sein" }
        val date = args.string("date")?.trim().orEmpty()
        require(date.isNotEmpty()) { "date fehlt" }
        buildJsonObject { put("result", api.convert(direction, date)) }
    },
    ToolHandler(
        declaration(
            "hijri_date_today",
            "Das heutige Datum im islamischen (Hijri) Kalender, z.B. für 'welches islamische Datum " +
                "haben wir heute', 'arabisches Datum' oder 'Hijri-Datum'.",
        )
    ) {
        buildJsonObject { put("hijri", (api.today()["hijri"] ?: JsonPrimitive("unbekannt"))) }
    },
    ToolHandler(
        declaration(
            "islamic_event_date",
            "Voraussichtliches/erwartetes Datum für ein islamisches Ereignis (Ramadan-Beginn, Eid al-Fitr, " +
                "Eid al-Adha, Hajj-Beginn, islamisches Neujahr, Aschura). Das Datum ist immer eine Schätzung, " +
                "da der genaue Tag von der Mondsichtung abhängt - das dem Nutzer auch so sagen.",
            mapOf(
                "event" to ("STRING" to "ramadan_start, eid_al_fitr, eid_al_adha, hajj_start, islamic_new_year oder ashura"),
            ),
            required = listOf("event"),
        )
    ) { args ->
        val event = args.string("event")?.trim().orEmpty()
        require(event.isNotEmpty()) { "event fehlt" }
        val events = api.events()
        buildJsonObject {
            put("event", event)
            put("value", events[event] ?: JsonPrimitive("unbekannt"))
            put("hinweis", "Geschätztes Datum, abhängig von der offiziellen Mondsichtung (kann sich um 1 Tag verschieben).")
        }
    },
    ToolHandler(
        declaration(
            "play_adhan",
            "Spielt den Adhan (Gebetsruf) für ein bestimmtes Gebet ab. Nur für geplante Jobs (Erinnerung " +
                "zur Gebetszeit) oder wenn der Nutzer ausdrücklich darum bittet.",
            mapOf("prayer" to ("STRING" to "fajr, dhuhr, asr, maghrib oder isha")),
            required = listOf("prayer"),
        )
    ) { args ->
        val prayer = args.string("prayer")?.lowercase()?.trim()
        require(prayer in PRAYERS) { "prayer muss fajr, dhuhr, asr, maghrib oder isha sein" }
        val base = settings.current.prayerAudioBaseUrl.trim().trimEnd('/')
        require(base.isNotEmpty()) { "prayerAudioBaseUrl ist nicht eingerichtet" }
        val voice = settings.current.prayerVoice.trim().ifEmpty { "Makkah" }
        val file = if (prayer == "fajr") "fajr.mp3" else "adhan.mp3"
        val url = "$base/$voice/$file"
        withContext(Dispatchers.Main) { radio.playSequence("${PRAYER_DISPLAY[prayer]} Adhan", listOf(url)) }
        buildJsonObject { put("status", "Adhan für ${PRAYER_DISPLAY[prayer]} gestartet ($voice)") }
    },
    ToolHandler(
        declaration(
            "play_quran",
            "Spielt eine Sure (oder einen Vers-Bereich daraus) ab, Vers für Vers, optional mit der " +
                "Übersetzung direkt nach jedem Vers. Suren-Nummer 1-114 immer selbst aus dem Namen " +
                "ableiten (z.B. 'Yasin' = 36, 'Al-Kahf' = 18, 'Ar-Rahman' = 55). Mit next/previous/repeat " +
                "von music_control kann danach vers- oder versgruppenweise gesprungen werden.",
            mapOf(
                "surah_number" to ("INTEGER" to "Sure 1 bis 114"),
                "surah_name" to ("STRING" to "Name der Sure, nur zur Bestätigung im Status, z.B. 'Yasin'"),
                "ayah_from" to ("INTEGER" to "erster Vers; leer = 1 (Sure von Anfang an)"),
                "ayah_to" to ("INTEGER" to "letzter Vers; leer = letzter Vers der Sure"),
                "qari" to ("STRING" to "Rezitator-Kennung; leer = zuletzt eingestellter Standard-Qari"),
                "translation" to ("BOOLEAN" to "true, um nach jedem Vers die Übersetzung abzuspielen"),
                "translation_language" to ("STRING" to "ur oder en; leer = eingestellte Standardsprache"),
            ),
            required = listOf("surah_number"),
        )
    ) { args ->
        val surah = args.number("surah_number")?.toInt() ?: throw IllegalArgumentException("surah_number fehlt")
        require(surah in 1..114) { "surah_number muss zwischen 1 und 114 liegen" }
        val ayahCount = SURAH_AYAH_COUNT[surah - 1]
        val ayahFrom = (args.number("ayah_from")?.toInt() ?: 1).coerceIn(1, ayahCount)
        val ayahTo = (args.number("ayah_to")?.toInt() ?: ayahCount).coerceIn(ayahFrom, ayahCount)

        val s = settings.current
        val base = s.quranAudioBaseUrl.trim().trimEnd('/')
        require(base.isNotEmpty()) { "quranAudioBaseUrl ist nicht eingerichtet" }
        val qari = args.string("qari")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: s.quranDefaultQari.trim().lowercase()
        require(qari.isNotBlank()) { "Kein Qari eingestellt - qari angeben oder zuerst set_quran_preferences aufrufen" }
        require(qari in QURAN_RECITERS) { "Unbekannter Qari '$qari'. Bekannt: ${QURAN_RECITERS.joinToString(", ")}" }

        val wantsTranslation = args.flag("translation")
        var translationFolder: String? = null
        var translationNote = ""
        if (wantsTranslation) {
            val lang = args.string("translation_language")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                ?: s.quranDefaultTranslationLanguage.takeIf { it != "none" }
            val narrator = s.quranDefaultTranslationNarrator.trim().lowercase()
            val pair = QURAN_TRANSLATIONS.firstOrNull { it.first == lang && (narrator.isEmpty() || it.second == narrator) }
            if (pair != null) translationFolder = "tr_${pair.first}_${pair.second}"
            else translationNote = "Übersetzung angefragt, aber keine passende Übersetzungssprache/-stimme eingestellt " +
                "(verfügbar: ${QURAN_TRANSLATIONS.joinToString(", ") { "${it.first}/${it.second}" }})."
        }

        val urls = mutableListOf<String>()
        for (ayah in ayahFrom..ayahTo) {
            val file = "${ayahFileStem(surah, ayah)}.mp3"
            urls += "$base/$qari/$file"
            if (translationFolder != null) urls += "$base/$translationFolder/$file"
        }
        val label = args.string("surah_name")?.takeIf { it.isNotBlank() } ?: "Sure $surah"
        withContext(Dispatchers.Main) { radio.playSequence(label, urls) }
        buildJsonObject {
            put(
                "status",
                "Spiele $label, Vers $ayahFrom bis $ayahTo${if (translationFolder != null) " mit Übersetzung" else ""} ($qari)",
            )
            if (translationNote.isNotEmpty()) put("hinweis", translationNote)
        }
    },
    ToolHandler(
        declaration(
            "set_quran_preferences",
            "Legt die Standardeinstellungen für Quran-Wiedergabe per Stimme fest: Qari (Rezitator), " +
                "Übersetzungssprache und Übersetzungs-Sprecher. Nur angegebene Felder werden geändert. " +
                "Bei Unsicherheit über gültige Namen vorher get_quran_options aufrufen.",
            mapOf(
                "qari" to ("STRING" to "Standard-Rezitator, z.B. 'alafasy', 'sudais', 'husary'"),
                "translation_language" to ("STRING" to "ur, en oder none"),
                "translation_narrator" to ("STRING" to "z.B. 'qadri', 'hashmi', 'shamshad', 'rwwad', 'walk'"),
            ),
        )
    ) { args ->
        val qari = args.string("qari")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (qari != null) require(qari in QURAN_RECITERS) { "Unbekannter Qari '$qari'. Bekannt: ${QURAN_RECITERS.joinToString(", ")}" }
        val narrator = args.string("translation_narrator")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (narrator != null) require(QURAN_TRANSLATIONS.any { it.second == narrator }) {
            "Unbekannter Übersetzungs-Sprecher '$narrator'. Bekannt: ${QURAN_TRANSLATIONS.joinToString(", ") { it.second }}"
        }
        settings.update { s ->
            s.copy(
                quranDefaultQari = qari ?: s.quranDefaultQari,
                quranDefaultTranslationLanguage = args.string("translation_language")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                    ?: s.quranDefaultTranslationLanguage,
                quranDefaultTranslationNarrator = narrator ?: s.quranDefaultTranslationNarrator,
            )
        }
        buildJsonObject {
            put("qari", settings.current.quranDefaultQari)
            put("translation_language", settings.current.quranDefaultTranslationLanguage)
            put("translation_narrator", settings.current.quranDefaultTranslationNarrator)
        }
    },
    ToolHandler(
        declaration("get_quran_preferences", "Zeigt die aktuellen Quran-Standardeinstellungen (Qari, Übersetzung).")
    ) {
        buildJsonObject {
            put("qari", settings.current.quranDefaultQari)
            put("translation_language", settings.current.quranDefaultTranslationLanguage)
            put("translation_narrator", settings.current.quranDefaultTranslationNarrator)
        }
    },
    ToolHandler(
        declaration("get_quran_options", "Listet alle verfügbaren Qaris (Rezitatoren) und Übersetzungssprachen/-sprecher auf.")
    ) {
        buildJsonObject {
            put("qaris", buildJsonArray { QURAN_RECITERS.forEach { add(JsonPrimitive(it)) } })
            put(
                "translations",
                buildJsonArray { QURAN_TRANSLATIONS.forEach { (lang, narrator) -> add(JsonPrimitive("$lang/$narrator")) } },
            )
        }
    },
    ToolHandler(
        declaration(
            "set_prayer_reminder",
            "Schaltet die automatische Ansage+Adhan-Wiedergabe für ein Gebet ein/aus und legt die Sprache " +
                "der Ansage fest (Urdu oder Englisch). Wirkt ab der nächsten täglichen Planung (einmal pro " +
                "Nacht), nicht rückwirkend für heute.",
            mapOf(
                "prayer" to ("STRING" to "fajr, dhuhr, asr, maghrib oder isha"),
                "enabled" to ("BOOLEAN" to "true = Erinnerung an, false = aus"),
                "language" to ("STRING" to "ur oder en; nur relevant wenn enabled=true"),
            ),
            required = listOf("prayer", "enabled"),
        )
    ) { args ->
        val prayer = args.string("prayer")?.lowercase()?.trim()
        require(prayer in PRAYERS) { "prayer muss fajr, dhuhr, asr, maghrib oder isha sein" }
        val enabled = args.flag("enabled")
        val language = args.string("language")?.lowercase()?.trim()?.takeIf { it in setOf("ur", "en") }
            ?: settings.current.prayerDefaultLanguage
        settings.update { s ->
            val entries = s.prayerReminderConfig.split(',').mapNotNull { e ->
                val p = e.substringBefore(':').trim()
                if (p.isEmpty() || p == prayer) null else e.trim()
            }.toMutableList()
            entries += "$prayer:${if (enabled) language else "off"}"
            s.copy(prayerReminderConfig = entries.joinToString(","))
        }
        buildJsonObject { put("status", "${PRAYER_DISPLAY[prayer]}-Erinnerung: ${if (enabled) "an ($language)" else "aus"}") }
    },
    ToolHandler(
        declaration("get_prayer_reminders", "Zeigt, für welche Gebete Erinnerungen an sind und in welcher Sprache.")
    ) {
        val config = settings.current.prayerReminderConfig
        val map = config.split(',').mapNotNull { e ->
            val p = e.substringBefore(':').trim()
            val v = e.substringAfter(':', "").trim()
            if (p.isEmpty()) null else p to v
        }.toMap()
        buildJsonObject {
            PRAYERS.forEach { p ->
                val v = map[p] ?: settings.current.prayerDefaultLanguage
                put(p, if (v == "off") "off" else v)
            }
        }
    },
)
