package com.chessvision.analyzer.engine

import android.content.Context
import com.chessvision.analyzer.data.DiagnosticStatus
import com.chessvision.analyzer.data.EngineConfig
import com.chessvision.analyzer.data.PlayStyle
import com.chessvision.analyzer.data.SearchArrow
import com.chessvision.analyzer.data.StrengthMode
import com.chessvision.analyzer.data.UciCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.atomic.AtomicLong

data class EngineSearchResult(
    val generation: Long,
    val fen: String,
    val arrows: List<SearchArrow>,
    val evalText: String,
    val isFinal: Boolean
)

/**
 * Manajer proses native Stockfish berbasis protokol UCI.
 * Menjalankan binary dari applicationInfo.nativeLibraryDir + "/libstockfish.so".
 * Membaca batas UCI_Elo & Skill Level langsung dari respons `uci`, menerapkan throttle
 * emit (early emit mulai depth >= 8, maksimal tiap ~130 ms), menjaga Hash/Transposition Table
 * tetap hangat di antara langkah normal, dan anti-stale `searchGeneration`.
 */
class StockfishEngine(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ioMutex = Mutex()

    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var readerJob: Job? = null
    private var activeSearchJob: Job? = null

    private val uciOkChannel = Channel<Unit>(Channel.CONFLATED)
    private val readyOkChannel = Channel<Unit>(Channel.CONFLATED)
    private val bestMoveChannel = Channel<String>(Channel.CONFLATED)
    private val uciHeaderLines = mutableListOf<String>()

    private val _diagnostics = MutableStateFlow(DiagnosticStatus())
    val diagnostics: StateFlow<DiagnosticStatus> = _diagnostics.asStateFlow()

    private val _capabilities = MutableStateFlow(UciCapabilities())
    val capabilities: StateFlow<UciCapabilities> = _capabilities.asStateFlow()

    @Volatile
    private var collectingUciHeader = false

    @Volatile
    private var appliedConfigSignature: String? = null

    @Volatile
    private var pendingNewGameReset = false

    @Volatile
    private var lastPlacement: String? = null

    @Volatile
    private var isInitialized = false

    @Volatile
    private var currentSearchListener: ((String) -> Unit)? = null

    private val searchGeneration = AtomicLong(0L)

    init {
        checkAvailability()
    }

    fun checkAvailability(): DiagnosticStatus {
        val libPath = "${context.applicationInfo.nativeLibraryDir}/libstockfish.so"
        val file = File(libPath)
        val exists = file.exists()
        val canExec = exists && (file.canExecute() || file.setExecutable(true))
        val error = when {
            !exists -> "Binary Stockfish tidak ditemukan di $libPath. Pastikan file arm64-v8a berada di app/src/main/jniLibs/arm64-v8a/libstockfish.so dan extractNativeLibs=\"true\"."
            !canExec -> "Binary Stockfish ditemukan tetapi tidak memiliki izin eksekusi ($libPath)."
            else -> null
        }
        val status = DiagnosticStatus(
            stockfishAvailable = exists && canExec,
            stockfishPath = libPath,
            stockfishError = error
        )
        _diagnostics.value = status
        return status
    }

    suspend fun start(): Boolean = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            if (isInitialized && process?.isAlive == true) return@withContext true

            val diag = checkAvailability()
            if (!diag.stockfishAvailable) return@withContext false

            return@withContext try {
                stopInternal()
                val pb = ProcessBuilder(diag.stockfishPath).apply {
                    redirectErrorStream(true)
                }
                val proc = pb.start()
                process = proc
                writer = BufferedWriter(OutputStreamWriter(proc.outputStream))

                synchronized(uciHeaderLines) { uciHeaderLines.clear() }
                collectingUciHeader = true

                val reader = BufferedReader(InputStreamReader(proc.inputStream))
                readerJob = scope.launch {
                    readStdoutLoop(reader)
                }

                sendRawLocked("uci")
                val uciReady = withTimeoutOrNull(4000L) { uciOkChannel.receive() } != null
                collectingUciHeader = false

                if (!uciReady) {
                    _diagnostics.value = diag.copy(
                        stockfishAvailable = false,
                        stockfishError = "Stockfish tidak merespons perintah 'uci' dalam 4 detik."
                    )
                    stopInternal()
                    return@withContext false
                }

                val caps = synchronized(uciHeaderLines) { parseUciCapabilities(uciHeaderLines) }
                _capabilities.value = caps

                sendRawLocked("isready")
                val ready = withTimeoutOrNull(4000L) { readyOkChannel.receive() } != null
                isInitialized = ready
                if (!ready) {
                    _diagnostics.value = diag.copy(
                        stockfishAvailable = false,
                        stockfishError = "Stockfish gagal mencapai status 'readyok'."
                    )
                    stopInternal()
                }
                ready
            } catch (e: Exception) {
                collectingUciHeader = false
                _diagnostics.value = diag.copy(
                    stockfishAvailable = false,
                    stockfishError = "Gagal menjalankan Stockfish: ${e.message}"
                )
                stopInternal()
                false
            }
        }
    }

    fun currentGeneration(): Long = searchGeneration.get()

    /**
     * Tandai bahwa pencarian berikutnya harus mengirim `ucinewgame` (dipakai hanya saat Reset/Scan manual).
     * Langkah permainan normal TIDAK mengirim `ucinewgame` agar Hash / Transposition Table tetap hangat.
     */
    fun requestNewGameReset() {
        pendingNewGameReset = true
        lastPlacement = null
    }

    suspend fun analyzePosition(
        fen: String,
        config: EngineConfig,
        onUpdate: (EngineSearchResult) -> Unit
    ): Long {
        val myGen = searchGeneration.incrementAndGet()
        activeSearchJob?.cancelAndJoin()
        activeSearchJob = scope.launch {
            if (searchGeneration.get() != myGen) return@launch
            if (!start()) return@launch

            val caps = _capabilities.value
            val sideToMove = fen.split(' ').getOrNull(1)?.firstOrNull() ?: 'w'
            val needsStyleCandidates = config.playStyle != PlayStyle.BALANCED || config.humanCalibrationEnabled
            val requestedMultiPv = if (needsStyleCandidates) {
                maxOf(config.multiPv, 4).coerceIn(1, 5)
            } else {
                config.multiPv.coerceIn(1, 5)
            }

            val latestByPv = mutableMapOf<Int, SearchArrow>()
            var lastEmitTimeMs = 0L
            var lastEmittedDepth = 0

            ioMutex.withLock {
                if (searchGeneration.get() != myGen) return@launch
                currentSearchListener = null
                latestByPv.clear()
                sendRawLocked("stop")
                drainChannels()

                val safeThreads = config.threads.coerceIn(1, 4)
                val safeHash = config.hashMb.coerceIn(16, 256)
                val clampedElo = config.targetElo.coerceIn(caps.uciEloMin, caps.uciEloMax)
                val clampedSkill = config.skillLevel.coerceIn(caps.skillLevelMin, caps.skillLevelMax)

                val cfgSig = "$safeThreads|$safeHash|$requestedMultiPv|${config.strengthMode}|$clampedElo|$clampedSkill"
                if (appliedConfigSignature != cfgSig) {
                    sendRawLocked("setoption name Threads value $safeThreads")
                    sendRawLocked("setoption name Hash value $safeHash")
                    sendRawLocked("setoption name MultiPV value $requestedMultiPv")

                    when (config.strengthMode) {
                        StrengthMode.MAX -> {
                            if (caps.supportsUciElo) sendRawLocked("setoption name UCI_LimitStrength value false")
                            if (caps.supportsSkillLevel) sendRawLocked("setoption name Skill Level value ${caps.skillLevelMax}")
                        }
                        StrengthMode.ELO -> {
                            if (caps.supportsSkillLevel) sendRawLocked("setoption name Skill Level value ${caps.skillLevelMax}")
                            if (caps.supportsUciElo) {
                                sendRawLocked("setoption name UCI_LimitStrength value true")
                                sendRawLocked("setoption name UCI_Elo value $clampedElo")
                            }
                        }
                        StrengthMode.SKILL_LEVEL -> {
                            if (caps.supportsUciElo) sendRawLocked("setoption name UCI_LimitStrength value false")
                            if (caps.supportsSkillLevel) sendRawLocked("setoption name Skill Level value $clampedSkill")
                        }
                    }
                    appliedConfigSignature = cfgSig
                }

                val placement = fen.substringBefore(' ').trim()
                val sendNewGame = shouldSendNewGame(
                    isManualReset = pendingNewGameReset,
                    isStartingPosition = placement == STARTING_PLACEMENT,
                    previousPlacement = lastPlacement
                )
                if (sendNewGame) {
                    sendRawLocked("ucinewgame")
                    pendingNewGameReset = false
                }
                lastPlacement = placement

                sendRawLocked("isready")
                withTimeoutOrNull(2000L) { readyOkChannel.receive() }
                drainChannels()
                if (searchGeneration.get() != myGen) return@launch

                currentSearchListener = { line ->
                    if (searchGeneration.get() == myGen) {
                        val parsed = parseInfoLine(line, sideToMove)
                        if (parsed != null) {
                            synchronized(latestByPv) {
                                if (searchGeneration.get() == myGen) {
                                    latestByPv[parsed.multiPv] = parsed
                                    val pv1Depth = latestByPv[1]?.depth ?: parsed.depth
                                    val now = System.currentTimeMillis()

                                    // Early emit mulai depth >= 8 dan throttle ~130ms agar panah stabil & tidak lompat-lompat
                                    val shouldEmit = pv1Depth >= MIN_EARLY_EMIT_DEPTH &&
                                        ((now - lastEmitTimeMs) >= UI_EMIT_THROTTLE_MS || pv1Depth > lastEmittedDepth)

                                    if (shouldEmit) {
                                        lastEmitTimeMs = now
                                        lastEmittedDepth = pv1Depth
                                        val sorted = latestByPv.values
                                            .sortedBy { it.multiPv }
                                            .take(requestedMultiPv)
                                        val evalText = sorted.firstOrNull()?.formatEval() ?: "--"
                                        onUpdate(
                                            EngineSearchResult(
                                                generation = myGen,
                                                fen = fen,
                                                arrows = sorted,
                                                evalText = evalText,
                                                isFinal = false
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                sendRawLocked("position fen $fen")
                val goCmd = if (config.useMoveTime) {
                    "go movetime ${config.moveTimeMs.coerceIn(60, 10000)}"
                } else {
                    "go depth ${config.depth.coerceIn(1, 24)}"
                }
                sendRawLocked(goCmd)
            }

            try {
                withTimeoutOrNull(15_000L) {
                    bestMoveChannel.receive()
                }
                if (searchGeneration.get() == myGen) {
                    synchronized(latestByPv) {
                        val sorted = latestByPv.values
                            .sortedBy { it.multiPv }
                            .take(requestedMultiPv)
                        if (sorted.isNotEmpty() && searchGeneration.get() == myGen) {
                            onUpdate(
                                EngineSearchResult(
                                    generation = myGen,
                                    fen = fen,
                                    arrows = sorted,
                                    evalText = sorted.first().formatEval(),
                                    isFinal = true
                                )
                            )
                        }
                    }
                }
            } finally {
                if (searchGeneration.get() == myGen) {
                    currentSearchListener = null
                }
                if (!isActive) {
                    ioMutex.withLock {
                        runCatching { sendRawLocked("stop") }
                    }
                }
            }
        }
        return myGen
    }

    suspend fun cancelSearch() {
        searchGeneration.incrementAndGet()
        currentSearchListener = null
        activeSearchJob?.cancelAndJoin()
        activeSearchJob = null
        ioMutex.withLock {
            if (process?.isAlive == true) {
                runCatching { sendRawLocked("stop") }
            }
            drainChannels()
        }
    }

    suspend fun shutdown() {
        activeSearchJob?.cancelAndJoin()
        ioMutex.withLock {
            stopInternal()
        }
    }

    private fun stopInternal() {
        currentSearchListener = null
        collectingUciHeader = false
        isInitialized = false
        appliedConfigSignature = null
        pendingNewGameReset = false
        lastPlacement = null
        runCatching {
            writer?.write("quit\n")
            writer?.flush()
        }
        runCatching { writer?.close() }
        writer = null
        readerJob?.cancel()
        readerJob = null
        runCatching { process?.destroy() }
        process = null
    }

    private suspend fun readStdoutLoop(reader: BufferedReader) {
        try {
            while (scope.isActive) {
                val line = reader.readLine() ?: break
                if (collectingUciHeader && (line.startsWith("id name ") || line.startsWith("option name "))) {
                    synchronized(uciHeaderLines) { uciHeaderLines.add(line) }
                }
                when {
                    line == "uciok" -> uciOkChannel.trySend(Unit)
                    line == "readyok" -> readyOkChannel.trySend(Unit)
                    line.startsWith("bestmove") -> bestMoveChannel.trySend(line)
                    line.startsWith("info ") -> currentSearchListener?.invoke(line)
                }
            }
        } catch (_: Exception) {
            // Stream ditutup saat engine berhenti
        }
    }

    private fun sendRawLocked(command: String) {
        val w = writer ?: return
        w.write(command)
        w.newLine()
        w.flush()
    }

    private fun drainChannels() {
        while (readyOkChannel.tryReceive().isSuccess) Unit
        while (bestMoveChannel.tryReceive().isSuccess) Unit
    }

    companion object {

        const val MIN_EARLY_EMIT_DEPTH = 8
        const val UI_EMIT_THROTTLE_MS = 130L
        const val STARTING_PLACEMENT = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR"

        /**
         * Hanya kirim `ucinewgame` saat reset manual atau saat posisi kembali ke posisi awal
         * setelah sebelumnya berada di tengah permainan (Hash tetap hangat di langkah normal).
         */
        fun shouldSendNewGame(
            isManualReset: Boolean,
            isStartingPosition: Boolean,
            previousPlacement: String?
        ): Boolean {
            return isManualReset ||
                (isStartingPosition && previousPlacement != null && previousPlacement != STARTING_PLACEMENT)
        }

        fun shouldAcceptResult(
            activeGeneration: Long,
            resultGeneration: Long,
            expectedFen: String?,
            resultFen: String
        ): Boolean {
            return activeGeneration == resultGeneration &&
                expectedFen != null &&
                expectedFen == resultFen
        }

        /**
         * Membaca nama engine serta batas `min`/`max` untuk `UCI_Elo` dan `Skill Level`
         * langsung dari output `uci` Stockfish.
         */
        fun parseUciCapabilities(lines: List<String>): UciCapabilities {
            var engineName = "Stockfish (arm64-v8a)"
            var eloRange: IntRange? = null
            var skillRange: IntRange? = null

            for (line in lines) {
                when {
                    line.startsWith("id name ") -> {
                        engineName = line.removePrefix("id name ").trim().ifEmpty { engineName }
                    }
                    line.startsWith("option name UCI_Elo type spin ") -> {
                        eloRange = parseSpinRange(line)
                    }
                    line.startsWith("option name Skill Level type spin ") -> {
                        skillRange = parseSpinRange(line)
                    }
                }
            }

            return UciCapabilities(
                engineName = engineName,
                supportsUciElo = eloRange != null,
                uciEloMin = eloRange?.first ?: 1320,
                uciEloMax = eloRange?.last ?: 3190,
                supportsSkillLevel = skillRange != null,
                skillLevelMin = skillRange?.first ?: 0,
                skillLevelMax = skillRange?.last ?: 20
            )
        }

        internal fun parseSpinRange(line: String): IntRange? {
            val tokens = line.split(Regex("\\s+"))
            var minVal: Int? = null
            var maxVal: Int? = null
            var i = 0
            while (i < tokens.size) {
                when (tokens[i]) {
                    "min" -> minVal = tokens.getOrNull(i + 1)?.toIntOrNull()
                    "max" -> maxVal = tokens.getOrNull(i + 1)?.toIntOrNull()
                }
                i++
            }
            return if (minVal != null && maxVal != null && maxVal >= minVal) {
                minVal..maxVal
            } else {
                null
            }
        }

        /**
         * Mem-parsing baris `info` UCI Stockfish menjadi [SearchArrow].
         * Skor `cp` dan `mate` dinormalisasi ke perspektif Putih (+ unggul Putih, - unggul Hitam).
         */
        fun parseInfoLine(line: String, sideToMove: Char): SearchArrow? {
            if (!line.startsWith("info ")) return null
            if (!line.contains(" pv ") || !line.contains(" score ")) return null
            if (line.contains(" upperbound") || line.contains(" lowerbound")) return null

            val tokens = line.split(Regex("\\s+"))
            var depth = 0
            var multiPv = 1
            var scoreCp: Int? = null
            var scoreMate: Int? = null
            var firstMove: String? = null

            var i = 1
            while (i < tokens.size) {
                when (tokens[i]) {
                    "depth" -> {
                        depth = tokens.getOrNull(i + 1)?.toIntOrNull() ?: depth
                        i += 2
                    }
                    "multipv" -> {
                        multiPv = tokens.getOrNull(i + 1)?.toIntOrNull() ?: multiPv
                        i += 2
                    }
                    "score" -> {
                        val type = tokens.getOrNull(i + 1)
                        val rawVal = tokens.getOrNull(i + 2)?.toIntOrNull()
                        if (rawVal != null) {
                            val normalized = if (sideToMove == 'b') -rawVal else rawVal
                            if (type == "cp") {
                                scoreCp = normalized
                                scoreMate = null
                            } else if (type == "mate") {
                                scoreMate = normalized
                                scoreCp = null
                            }
                        }
                        i += 3
                    }
                    "pv" -> {
                        firstMove = tokens.getOrNull(i + 1)
                        break
                    }
                    else -> i++
                }
            }

            val move = firstMove ?: return null
            val coords = parseUciMove(move) ?: return null

            return SearchArrow(
                multiPv = multiPv,
                uciMove = move,
                fromFile = coords.fromFile,
                fromRank = coords.fromRank,
                toFile = coords.toFile,
                toRank = coords.toRank,
                promotion = coords.promotion,
                scoreCp = scoreCp,
                scoreMate = scoreMate,
                depth = depth
            )
        }

        data class ParsedUciMove(
            val fromFile: Int,
            val fromRank: Int,
            val toFile: Int,
            val toRank: Int,
            val promotion: Char?
        )

        fun parseUciMove(uci: String): ParsedUciMove? {
            if (uci.length < 4) return null
            val ff = uci[0] - 'a'
            val fr = uci[1] - '1'
            val tf = uci[2] - 'a'
            val tr = uci[3] - '1'
            if (ff !in 0..7 || fr !in 0..7 || tf !in 0..7 || tr !in 0..7) return null
            val promo = if (uci.length >= 5) uci[4].uppercaseChar() else null
            return ParsedUciMove(ff, fr, tf, tr, promo)
        }
    }
}
