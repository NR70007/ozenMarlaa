package com.arbelonson.ozen

import com.arbelonson.ozen.core.AppSettings
import com.arbelonson.ozen.core.CloudHTTP
import com.arbelonson.ozen.core.CloudKeyCheck
import com.arbelonson.ozen.core.CloudProvider
import com.arbelonson.ozen.core.CloudSpeech
import com.arbelonson.ozen.core.GeminiSpeech
import com.arbelonson.ozen.core.HomeServer
import com.arbelonson.ozen.core.HomeServerCheck
import com.arbelonson.ozen.core.TranscriptionEngineKind
import com.arbelonson.ozen.core.UILanguage
import com.arbelonson.ozen.core.UrlConnectionCloudHTTP
import com.arbelonson.ozen.core.tr
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class EngineSettings(
    private val settings: SettingsHolder,
    private val cloudKeys: CloudKeyStore,
    private val homeServerCode: HomeServerCodeStore,
    private val checkHomeComputer: suspend () -> HomeServerCheck,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val http: CloudHTTP = UrlConnectionCloudHTTP(),
    private val restartIfRunning: () -> Unit,
) {
    private var beamRestart: Job? = null

    /**
     * The phone's built-in recognition comes first: chosen here it is
     * Google's online service, which writes Mongolian best.
     */
    val engines = listOf(TranscriptionEngineKind.AppleSpeech, TranscriptionEngineKind.Cloud, TranscriptionEngineKind.WhisperKit, TranscriptionEngineKind.HomeServer)

    val chosenEngine: TranscriptionEngineKind
        get() = shownEngine(settings.current.value)

    private val cloudIsTheEngine get() = settings.current.value.engine == TranscriptionEngineKind.Cloud

    private val homeComputerIsTheEngine get() = settings.current.value.engine == TranscriptionEngineKind.HomeServer

    private val provider get() = settings.current.value.cloudProvider

    fun chooseEngine(kind: TranscriptionEngineKind) {
        val now = settings.current.value
        if (now.engine == kind && (kind != TranscriptionEngineKind.AppleSpeech || now.allowServerFallbackForAppleSpeech)) return
        settings.change {
            it.engine = kind
            if (kind == TranscriptionEngineKind.AppleSpeech) it.allowServerFallbackForAppleSpeech = true
        }
        restart()
    }

    /** Every engine is told the language, so captions running on any of them start again in the new one. */
    fun chooseSpokenLanguage(language: UILanguage) {
        if (settings.current.value.spokenLanguage == language) return
        settings.change {
            // As on the iPhone: on the old language's recommended model, the
            // new one's comes along (its "may be misheard" cutoffs, and the
            // name saved with each conversation); one chosen by hand stays.
            val followsPhoneModel = it.whisperModelVariant == it.phoneModel.variant
            it.spokenLanguage = language
            if (followsPhoneModel) it.whisperModelVariant = it.phoneModel.variant
        }
        restart()
    }

    fun chooseCloudService(service: CloudProvider) {
        if (provider == service) return
        settings.change { it.cloudProvider = service }
        forgetKeyCheck()
        if (cloudIsTheEngine) restart()
    }

    fun chooseCloudModel(model: String) {
        if (settings.current.value.cloudModel == model) return
        settings.change { it.cloudModel = model }
        if (cloudIsTheEngine) restart()
    }

    private val geminiModelsState = MutableStateFlow<List<GeminiSpeech.Model>>(emptyList())

    /** The general Gemini models the saved key may use, as Google listed them; empty until it answers. */
    val geminiModels: StateFlow<List<GeminiSpeech.Model>> = geminiModelsState.asStateFlow()

    /** Asks Google which models the saved Gemini key may use, for the model list under the key. */
    fun loadGeminiModels() {
        if (provider != CloudProvider.Gemini) return
        scope.launch {
            val key = withContext(io) { cloudKeys.read(CloudProvider.Gemini) } ?: return@launch
            val response = runCatching { http.send(GeminiSpeech.modelsRequest(key)) }.getOrNull() ?: return@launch
            val models = GeminiSpeech.models(response)
            if (models.isNotEmpty()) geminiModelsState.value = models
        }
    }

    /** What the Keystore held when last looked at, so drawing Settings never opens it on the main thread. */
    val cloudKeysHeld = MutableStateFlow<Set<CloudProvider>>(emptySet())

    val pairingCodeHeld = MutableStateFlow(false)

    private val credentialWork = Mutex()

    private val keyCheckState = MutableStateFlow<CloudKeyCheck?>(null)

    /** What trying the saved key at its service showed, for the key row under the field; null until a reply. */
    val cloudKeyCheck: StateFlow<CloudKeyCheck?> = keyCheckState.asStateFlow()

    private val keyCheckGeneration = AtomicInteger()

    private fun forgetKeyCheck(): Int {
        val generation = keyCheckGeneration.incrementAndGet()
        keyCheckState.value = null
        return generation
    }

    suspend fun loadKeyState() = credentialWork.withLock {
        val held = withContext(io) { CloudProvider.entries.filter { cloudKeys.hasKey(it) }.toSet() to (homeServerCode.read() != null) }
        cloudKeysHeld.value = held.first
        pairingCodeHeld.value = held.second
    }

    fun hasCloudKey(): Boolean = provider in cloudKeysHeld.value

    fun cloudSoundAcknowledged(): Boolean = provider in settings.current.value.cloudSoundAcknowledged

    fun acknowledgeCloud(service: CloudProvider) {
        if (service in settings.current.value.cloudSoundAcknowledged) return
        settings.change { it.cloudSoundAcknowledged = it.cloudSoundAcknowledged + service }
    }

    suspend fun saveCloudKey(draft: String): Boolean {
        return withContext(NonCancellable) {
            val key = draft.trim()
            if (key.isEmpty() || !cloudSoundAcknowledged()) return@withContext false
            val service = provider
            var generation = 0
            credentialWork.withLock {
                if (!withContext(io) { cloudKeys.save(key, service) }) return@withContext false
                cloudKeysHeld.value = cloudKeysHeld.value + service
                generation = forgetKeyCheck()
            }
            checkSavedKey(service, key, generation)
            if (cloudIsTheEngine) restart()
            true
        }
    }

    /**
     * After the app starts again a saved key has no check yet: it is checked
     * once when the cloud section shows, so a key the service refuses says
     * so instead of reading as a green "Key saved on the phone".
     */
    suspend fun checkSavedKeyIfUnchecked() {
        if (keyCheckState.value != null) return
        val service = provider
        val generation = keyCheckGeneration.get()
        val key = withContext(io) { cloudKeys.read(service) } ?: return
        checkSavedKey(service, key, generation)
    }

    private fun checkSavedKey(service: CloudProvider, key: String, generation: Int) {
        scope.launch {
            val result = CloudKeyCheck.result(service, key, http)
            val stillSaved = withContext(io) { cloudKeys.read(service) == key }
            if (generation == keyCheckGeneration.get() && provider == service && stillSaved) keyCheckState.value = result
        }
    }

    suspend fun deleteCloudKey() {
        withContext(NonCancellable) {
            val service = provider
            credentialWork.withLock {
                withContext(io) { cloudKeys.remove(service) }
                cloudKeysHeld.value = cloudKeysHeld.value - service
                forgetKeyCheck()
            }
            if (cloudIsTheEngine) restart()
        }
    }

    /** Whether the address reached the disk. An unchanged address counts as saved unless the last write failed, then it is written again. */
    fun saveHomeComputerAddress(draft: String): Boolean {
        val stored = storeHomeComputerAddress(draft)
        if (stored.changed && homeComputerIsTheEngine) restart()
        return stored.written
    }

    private class AddressStored(val written: Boolean, val changed: Boolean)

    private fun storeHomeComputerAddress(draft: String): AddressStored {
        val address = draft.trim()
        // A switch or slider's change may still be on its way to the disk;
        // the last write's answer is only known once it lands.
        settings.waitForWrites()
        if (settings.current.value.homeServerAddress == address) {
            if (!settings.saveFailed.value) return AddressStored(written = true, changed = false)
            return AddressStored(written = reachedDisk(settings.changeAndSave {}), changed = false)
        }
        val saved = settings.changeAndSave {
            it.homeServerAddress = address
            it.homeServerCertificatePin = null
        }
        return AddressStored(written = reachedDisk(saved), changed = true)
    }

    // Its own save, or one another change made right after it: that one
    // wrote all the settings, this address with them. The shared flag alone
    // could be another change's failure after this save went through. That
    // other change's write may still be on its way, so it is waited for.
    private fun reachedDisk(saved: Boolean): Boolean {
        if (saved) return true
        settings.waitForWrites()
        return !settings.saveFailed.value
    }

    fun hasPairingCode(): Boolean = pairingCodeHeld.value

    suspend fun savePairingCode(draft: String): Boolean {
        return withContext(NonCancellable) {
            val stored = storePairingCode(draft)
            if (stored && homeComputerIsTheEngine) restart()
            stored
        }
    }

    private suspend fun storePairingCode(draft: String): Boolean {
        val code = draft.trim()
        if (code.isEmpty()) return false
        credentialWork.withLock {
            if (!withContext(io) { homeServerCode.save(code) }) return false
            pairingCodeHeld.value = true
        }
        return true
    }

    suspend fun deletePairingCode() {
        withContext(NonCancellable) {
            credentialWork.withLock {
                withContext(io) { homeServerCode.remove() }
                pairingCodeHeld.value = false
            }
            if (homeComputerIsTheEngine) restart()
        }
    }

    fun chooseBeam(beam: Int) {
        val chosen = beam.coerceIn(AppSettings.homeServerBeamRange)
        if (settings.current.value.homeServerBeam == chosen) return
        settings.change { it.homeServerBeam = chosen }
        beamRestart?.cancel()
        if (!homeComputerIsTheEngine) return
        beamRestart = scope.launch {
            delay(BEAM_SETTLE_MILLIS)
            if (homeComputerIsTheEngine) restartIfRunning()
        }
    }

    /** Counts pairings from a computer's link, so an open Settings shows the code they saved. */
    val computerPairings = MutableStateFlow(0)

    /** A new computer paired from its code: captions start again on it. */
    fun pairedWithAComputer() {
        pairingCodeHeld.value = true
        computerPairings.value += 1
        restart()
    }

    /**
     * As on the iPhone, a restart carries the current beam too: one still
     * settling from the slider would only reconnect a second time.
     */
    private fun restart() {
        beamRestart?.cancel()
        beamRestart = null
        restartIfRunning()
    }

    fun canTestConnection(addressDraft: String, codeDraft: String, codeSaved: Boolean): Boolean {
        val saved = settings.current.value.homeServerAddress
        val address = HomeServer.url(saved) != null || HomeServer.unsavedAddress(addressDraft, saved) != null
        return address && (codeSaved || codeDraft.isNotBlank())
    }

    /**
     * What `storeHomeComputerEntries` kept: whether the typed code reached the disk, whether captions were started again,
     * and whether the address is on the disk (false when the phone could not write it, so it would revert after a relaunch).
     */
    class EntriesStored(val codeStored: Boolean, val restarted: Boolean, val addressKept: Boolean = true)

    private suspend fun storeHomeComputerEntries(addressDraft: String, pairingCodeDraft: String): EntriesStored =
        withContext(NonCancellable) {
            val address = HomeServer.unsavedAddress(addressDraft, settings.current.value.homeServerAddress)
            // An address kept only in memory by a failed write is written again, not taken for saved.
            // Off the main thread: it waits for the disk, as do the writes still on their way.
            val addressStored = withContext(io) {
                settings.waitForWrites()
                when {
                    address != null -> storeHomeComputerAddress(address)
                    settings.saveFailed.value -> storeHomeComputerAddress(settings.current.value.homeServerAddress)
                    else -> AddressStored(written = true, changed = false)
                }
            }
            val addressChanged = addressStored.changed
            val codeStored = storePairingCode(pairingCodeDraft)
            // Both entries are stored before captions start again, once.
            val restarted = (addressChanged || codeStored) && homeComputerIsTheEngine
            if (restarted) restart()
            EntriesStored(codeStored, restarted, addressStored.written)
        }

    /** Stores a typed code and address, restarts captions once for them, then tries the connection. */
    suspend fun testConnection(addressDraft: String, pairingCodeDraft: String = "", onStored: (EntriesStored) -> Unit = {}): HomeServerCheck {
        onStored(storeHomeComputerEntries(addressDraft, pairingCodeDraft))
        return checkHomeComputer()
    }

    /** False when a typed key or the address could not be stored, so Settings can stay open and say so instead of closing on it. */
    suspend fun saveUnsavedEntries(
        cloudKeyDraft: String,
        addressDraft: String,
        pairingCodeDraft: String,
        onStored: (EntriesStored) -> Unit = {},
        onKeyKept: (Boolean) -> Unit = {},
    ): Boolean {
        val stored = storeHomeComputerEntries(addressDraft, pairingCodeDraft)
        onStored(stored)
        val keyKept = cloudKeyDraft.isBlank() || saveCloudKey(cloudKeyDraft)
        onKeyKept(keyKept)
        return keyKept && stored.addressKept
    }

    companion object {
        /**
         * The engine Settings shows as chosen: the built-in recognition only
         * when picked there (online); on the phone alone it only stands in
         * for the phone's model.
         */
        fun shownEngine(settings: AppSettings): TranscriptionEngineKind = settings.engine.let {
            if (it == TranscriptionEngineKind.AppleSpeech && !settings.allowServerFallbackForAppleSpeech) TranscriptionEngineKind.WhisperKit else it
        }

        const val BEAM_SETTLE_MILLIS = 1_000L

        fun cloudModelName(model: String): String =
            if (model == GeminiSpeech.MODEL) "Gemini Transcribe" else if (model == CloudSpeech.FAST_MODEL) tr("מהיר (Gemini Flash Lite)", "Fast (Gemini Flash Lite)") else tr("מדויק יותר, קצת יותר איטי (Gemini Flash)", "More accurate, a bit slower (Gemini Flash)")

        fun beamDescription(beam: Int): String {
            val top = AppSettings.homeServerBeamRange.last
            return when {
                beam <= 1 -> tr("1 מתוך %1, הכי מהיר", "1 of %1, fastest", listOf("$top"))
                beam == AppSettings.default.homeServerBeam -> tr("%1 מתוך %2, הרגיל", "%1 of %2, usual", listOf("$beam", "$top"))
                beam >= top -> tr("%1 מתוך %1, הכי איטי", "%1 of %1, slowest", listOf("$top"))
                else -> tr("%1 מתוך %2", "%1 of %2", listOf("$beam", "$top"))
            }
        }
    }
}
