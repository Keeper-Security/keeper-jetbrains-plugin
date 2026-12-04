package keepersecurity.service

import com.intellij.openapi.diagnostic.Logger
import keepersecurity.model.KeeperCliFlavor
import keepersecurity.model.KeeperCliInstall
import keepersecurity.util.KeeperCliDetector
import keepersecurity.util.KeeperCliSafety
import java.io.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Persistent Keeper shell service with robust prompt detection, lazy loading, and OS-specific optimizations
 */
object KeeperShellService {
    private val logger = Logger.getInstance(KeeperShellService::class.java)
    
    // Process management
    @Volatile private var process: Process? = null
    @Volatile private var writer: OutputStreamWriter? = null
    @Volatile private var reader: BufferedReader? = null
    
    // State management
    private val shellReady = AtomicBoolean(false)
    /**
     * Flips to true when [waitForShellInitialization] sees Commander's
     * interactive password prompt — i.e. the persistent-login token is
     * missing or expired and Commander is asking for a master password we
     * can't supply over a piped stdin. Read by callers via [isAuthRequired]
     * so they can surface a precise "not logged in" message instead of a
     * generic "shell failed to start".
     */
    private val authRequired = AtomicBoolean(false)
    private val commandLock = ReentrantLock()
    
    // Track if this is the first time starting (for better UX messaging)
    private val firstStart = AtomicBoolean(true)
    
    // Command execution
    private val currentCommand = AtomicReference<CommandExecution?>(null)
    
    // Output buffer for continuous reading
    private val outputBuffer = StringBuilder()
    private val bufferLock = ReentrantLock()
    
    // Reader thread
    @Volatile private var readerThread: Thread? = null
    
    // OS detection
    private val isWindows = System.getProperty("os.name").lowercase().contains("windows")
    private val isMacOS = System.getProperty("os.name").lowercase().contains("mac")
    private val isLinux = System.getProperty("os.name").lowercase().contains("linux")
    
    /**
     * The CLI (Keeper Commander or Keeper SMK) the running shell was started with.
     * Resolved on every shell start by [resolveActiveCli] and fixed for the life
     * of that shell process. Null until the first start.
     */
    @Volatile private var activeCli: KeeperCliInstall? = null

    /**
     * Installs from the last full detection. Lets a restart reuse the saved CLI
     * without running `--version` on every candidate again. Cleared by [switchCli].
     */
    @Volatile private var cachedInstalls: List<KeeperCliInstall>? = null

    /** The auto-pick notice is shown at most once per IDE session. */
    private val autoPickNoticeShown = AtomicBoolean(false)

    /** Set by the plugin layer to tell the user when an install was auto-picked from several. */
    @Volatile var autoPickListener: ((picked: KeeperCliInstall, all: List<KeeperCliInstall>) -> Unit)? = null

    data class CommandExecution(
        val future: CompletableFuture<String>,
        val commandText: String,
        val startTime: Long = System.currentTimeMillis()
    )
    
    /**
     * Check if running in test mode to avoid biometric prompts
     */
    private fun isTestMode(): Boolean {
        return System.getProperty("keeper.test.mode") == "true" ||
               System.getProperty("keeper.skip.auth") == "true"
    }
    
    /**
     * Log comprehensive diagnostic information
     */
    private fun logDiagnosticInfo() {
        logger.warn("=== DIAGNOSTIC INFORMATION ===")
        logger.warn("OS: ${System.getProperty("os.name")}")
        logger.warn("User: ${System.getProperty("user.name")}")
        logger.warn("Home: ${System.getProperty("user.home")}")
        logger.warn("Working Dir: ${System.getProperty("user.dir")}")
        logger.warn("Java Version: ${System.getProperty("java.version")}")
        logger.warn("PATH: ${System.getenv("PATH")}")
        val smkRoot = File(System.getProperty("user.home"), KeeperCliFlavor.SMK_ROOT_DIR_NAME)
        logger.warn("SMK root ${smkRoot.path} exists: ${smkRoot.isDirectory}" +
            (smkRoot.list()?.let { " (hosts: ${it.joinToString()})" } ?: ""))
    }

    /** Every working Keeper Commander / Keeper SMK CLI on this machine (runs `--version` on each). */
    fun detectInstalls(): List<KeeperCliInstall> = KeeperCliDetector.forCurrentSystem().detectAll()

    /** The CLI the current (or last) shell was started with, or null if none has started yet. */
    fun getActiveCli(): KeeperCliInstall? = activeCli

    /**
     * Picks the CLI for the next shell, applying [KeeperCliSelection] rules.
     *
     * If a saved choice is already in [cachedInstalls] and still executable, it's
     * used without detection. Otherwise every install is detected again.
     * Throws [KeeperCliUnavailableException] with a user-facing message if the
     * saved choice is gone or nothing is installed.
     */
    private fun resolveActiveCli(): KeeperCliInstall {
        val saved = KeeperCliSelection.loadSaved()
        if (saved != null) {
            cachedInstalls?.firstOrNull { it.id == saved.id }
                ?.takeIf { it.isModule || File(it.path).canExecute() }
                ?.let { return it }
        }
        val installs = detectInstalls().also { cachedInstalls = it }
        return when (val resolution = KeeperCliSelection.resolve(installs, saved)) {
            is KeeperCliSelection.Resolution.Active -> {
                // Remember the first resolution, even with a single install, so
                // installing another CLI later can't silently move the user to a
                // different vault. After this, only Switch Keeper CLI changes it.
                if (saved == null) KeeperCliSelection.save(resolution.install)
                if (resolution.autoPickedFromMany && autoPickNoticeShown.compareAndSet(false, true)) {
                    runCatching { autoPickListener?.invoke(resolution.install, installs) }
                        .onFailure { logger.warn("Auto-pick notice failed", it) }
                }
                resolution.install
            }
            is KeeperCliSelection.Resolution.SavedMissing -> {
                val savedName = resolution.saved.label ?: resolution.saved.id
                val others = if (resolution.available.isEmpty()) "No other Keeper CLI was found."
                    else "Found instead:\n" + resolution.available.joinToString("\n") { "  - ${it.displayLabel()}: ${it.path}" }
                throw KeeperCliUnavailableException(
                    "The selected Keeper CLI is no longer available:\n  $savedName\n  (${resolution.saved.id})\n\n" +
                        "$others\n\nUse Tools > Keeper Vault > Switch Keeper CLI to choose another one."
                )
            }
            KeeperCliSelection.Resolution.NoneFound -> {
                logDiagnosticInfo()
                throw KeeperCliUnavailableException(getKeeperCLIMissingMessage())
            }
        }
    }

    /**
     * Makes [install] the CLI to use and stops the running shell, so the next
     * Keeper action starts a fresh shell with it. Waits for any in-flight
     * command to finish first.
     */
    fun switchCli(install: KeeperCliInstall) {
        KeeperCliSelection.save(install)
        commandLock.withLock {
            if (process != null) stopShell() else cleanup()
            activeCli = null
            cachedInstalls = null
            authRequired.set(false)
        }
        logger.info("Switched Keeper CLI to ${install.displayLabel()} at ${install.path}")
    }

    /**
     * Get detailed error message for missing Keeper CLI
     */
    private fun getKeeperCLIMissingMessage(): String {
        val username = System.getProperty("user.name")
        return when {
            isWindows -> """
                Keeper Commander CLI not found on Windows
                
                Please install it using one of these methods:
                
                1. Using pip (recommended):
                   pip install keepercommander
                
                2. Using pip3:
                   pip3 install keepercommander
                
                3. Using Python directly:
                   python -m pip install keepercommander
                
                After installation:
                - Restart your IDE completely
                - Run 'keeper login' in Command Prompt
                - Authenticate with your Keeper account
                
                Make sure Python and pip are in your Windows PATH.
            """.trimIndent()
            
            isMacOS -> """
                Keeper Commander CLI not found on macOS
                
                Based on your system, the issue is likely that your IDE cannot find the Keeper CLI
                installed in your Python user directory.
                
                SOLUTION 1 - Run IDE from terminal (Quick fix):
                1. Close your IDE completely
                2. Open Terminal and run:
                   export PATH="/Users/$username/Library/Python/3.9/bin:${"$"}PATH"
                   open -a "IntelliJ IDEA"  # Replace with your IDE name
                
                SOLUTION 2 - Create a system-wide symlink:
                   sudo ln -sf /Users/$username/Library/Python/3.9/bin/keeper /usr/local/bin/keeper
                
                SOLUTION 3 - Reinstall globally:
                   sudo pip3 install keepercommander
                
                After applying any solution, restart your IDE and try again.
            """.trimIndent()
            
            else -> """
                Keeper Commander CLI not found on Linux
                
                Please install it using one of these methods:
                
                1. Using pip3 (recommended):
                   pip3 install keepercommander
                
                2. Using system package manager (if available):
                   sudo apt install keepercommander  # Ubuntu/Debian
                   sudo yum install keepercommander   # CentOS/RHEL
                
                3. Using pip with user install:
                   pip3 install --user keepercommander
                
                After installation, restart your IDE and try again.
                
                If Keeper CLI is already installed, try running IDE from terminal
            """.trimIndent()
        } + "\n\nUsing Keeper SMK? Run your deployment's Commander setup.sh installer. It installs " +
            "~/${KeeperCliFlavor.SMK_ROOT_DIR_NAME}/<host>/bin/keeper-smk, which the plugin finds " +
            "automatically (it doesn't need to be on PATH).\n\n" +
            "Then run 'keeper login' (or 'keeper-smk login' for SMK) to authenticate."
    }
    
    /**
     * Get OS-specific timeout for shell initialization
     */
    private fun getShellInitTimeout(): Long {
        return when {
            isWindows -> 120_000L  // 2 minutes for Windows (slow auth + sync)
            isMacOS -> 120_000L    // 2 minutes for macOS (handles throttling + auth)
            isLinux -> 90_000L     // 1.5 minutes for Linux (handles throttling)
            else -> 90_000L        // 1.5 minutes default for unknown OS
        }
    }
    
    /**
     * Get OS-specific timeout description
     */
    private fun getTimeoutDescription(): String {
        return when {
            isWindows -> "up to 2 minutes on Windows (authentication + sync)"
            isMacOS -> "up to 2 minutes on macOS"
            isLinux -> "up to 1.5 minutes on Linux" 
            else -> "up to 1.5 minutes"
        }
    }
    
    /**
     * Start the persistent keeper shell
     */
    fun startShell(): Boolean {
        // BYPASS AUTHENTICATION IN TESTS
        if (isTestMode()) {
            logger.info("TEST MODE: Bypassing shell startup - returning success immediately")
            shellReady.set(true)
            return true
        }
        
        if (shellReady.get()) {
            logger.debug("Shell already running")
            return true
        }
        
        // The whole start runs under commandLock, so switchCli() can't stop a shell
        // halfway through starting (which used to leave the old CLI running), and two
        // callers can't start two shells. The lock is reentrant, so
        // executeCommand -> ensureShellRunning -> startShell still works.
        commandLock.withLock {
            if (shellReady.get()) {
                logger.debug("Shell started by another caller while we waited")
                return true
            }

            // Resolved outside the try below, so a missing or removed CLI reaches the
            // user with its own message, not wrapped as "Failed to start Keeper shell".
            val cli = resolveActiveCli()
            activeCli = cli
            logger.info("Using ${cli.displayLabel()} at ${cli.path}")

            try {
                // Better logging for first-time vs restart
                if (firstStart.get()) {
                    logger.info("Starting Keeper shell on first use (user action triggered)")
                    firstStart.set(false)
                } else {
                    logger.info("Restarting Keeper shell")
                }

                // e.g. "/usr/local/bin/keeper shell", "~/.keeper-smk/<host>/bin/keeper-smk shell",
                // or "python3 -m keepercommander shell"
                val processBuilder = ProcessBuilder(cli.commandLine("shell"))

                logger.info("Starting process: ${processBuilder.command().joinToString(" ")}")

                // Disable colorized output to avoid ANSI artifacts in parsed JSON
                processBuilder.environment().apply {
                    put("NO_COLOR", "1")
                    put("CLICOLOR", "0")
                }

                process = processBuilder
                    .redirectErrorStream(true)
                    .start()

                writer = OutputStreamWriter(process!!.outputStream)
                reader = BufferedReader(InputStreamReader(process!!.inputStream))

                // Verify process started successfully
                Thread.sleep(1000)
                if (process?.isAlive != true) {
                    logger.warn("Keeper process died immediately after start")
                    cleanup()
                    throw RuntimeException("Keeper process failed to start")
                }

                // Start the output reader thread
                startReaderThread()

                // Wait for shell to be ready using OS-specific strategies
                val success = waitForShellInitialization()

                if (success) {
                    shellReady.set(true)
                    logger.info("Keeper shell ready! Can now execute commands.")
                } else {
                    cleanup()
                    logger.warn("Failed to initialize Keeper shell")
                }

                return success

            } catch (e: IOException) {
                val errorMessage = when {
                    e.message?.contains("CreateProcess error=2") == true -> getKeeperCLIMissingMessage()
                    e.message?.contains("No such file or directory") == true -> getKeeperCLIMissingMessage()
                    else -> "Failed to start Keeper shell: ${e.message}"
                }

                logger.warn(errorMessage, e)
                cleanup()
                throw RuntimeException(errorMessage, e)

            } catch (e: Exception) {
                logger.warn("Failed to start Keeper shell", e)
                cleanup()
                throw RuntimeException("Failed to start Keeper shell: ${e.message}", e)
            }
        }
    }
    
    private fun startReaderThread() {
        readerThread = Thread({
            logger.debug("Reader thread started")
            
            try {
                val buffer = CharArray(256)
                val lineBuffer = StringBuilder()
                
                while (process?.isAlive == true && !Thread.currentThread().isInterrupted) {
                    if (reader?.ready() == true) {
                        val charsRead = reader?.read(buffer) ?: -1
                        if (charsRead > 0) {
                            val chunk = String(buffer, 0, charsRead)
                            processOutputChunk(chunk, lineBuffer)
                        }
                    } else {
                        Thread.sleep(100)
                    }
                }
            } catch (e: InterruptedException) {
                logger.debug("Reader thread interrupted")
            } catch (e: Exception) {
                logger.warn("Reader thread error", e)
            } finally {
                logger.debug("Reader thread stopped")
            }
        }, "KeeperShell-Reader")
        
        readerThread?.isDaemon = true
        readerThread?.start()
    }
    
    private fun processOutputChunk(chunk: String, lineBuffer: StringBuilder) {
        bufferLock.withLock {
            outputBuffer.append(chunk)
            lineBuffer.append(chunk)
            
            // Process complete lines
            val lines = lineBuffer.toString().split('\n')
            if (lines.size > 1) {
                // Process all complete lines except the last (which might be partial)
                for (i in 0 until lines.size - 1) {
                    val line = lines[i].replace('\r', ' ').trim()
                    if (line.isNotEmpty()) {
                        processCompleteLine(line)
                    }
                }
                
                // Keep the last partial line in the buffer
                lineBuffer.clear()
                lineBuffer.append(lines.last())
            }
            
            // Check for prompt in the current buffer (including partial lines)
            val currentText = outputBuffer.toString()
            if (isShellReady(currentText)) {
                handleShellReady()
            }
            
            // Check for command completion
            currentCommand.get()?.let { execution ->
                if (isCommandComplete(currentText)) {
                    handleCommandComplete(execution, currentText)
                }
            }
        }
    }
    
    private fun processCompleteLine(line: String) {
        when {
            line.contains("urllib3") -> logger.debug("Warning: $line")
            line.contains("#") && line.length > 50 -> logger.debug("Banner: ASCII art")
            line.contains("Keeper") && line.contains("Commander") -> logger.info("Banner: $line")
            line.contains("version") -> logger.info("Version: $line")
            line.contains("Logging in") -> logger.info("Auth: Starting authentication...")
            line.contains("Successfully authenticated") -> {
                logger.info("Auth: $line")
                if (isWindows) logger.info("Windows: Authentication successful, preparing vault...")
            }
            line.contains("Syncing") -> {
                logger.info("Sync: $line")
                if (isWindows) logger.info("Windows: Syncing vault data...")
            }
            line.contains("Decrypted") -> {
                logger.info("Sync: $line")
                if (isWindows) logger.info("Windows: Vault sync complete!")
            }
            line.contains("My Vault>") -> logger.info("Shell ready: $line")
            line.contains("Not logged in>") -> logger.warn("Shell ready but not authenticated: $line")
            line.contains("breachwatch") -> logger.debug("Info: $line")
            line.trim().isNotEmpty() -> logger.debug("Output: $line")
            line.contains("Not logged in>") -> logger.warn("Shell ready but not authenticated")
        }
    }
    
    private fun isShellReady(text: String): Boolean {
        return text.contains("My Vault>") || 
               text.contains("Keeper>") ||
               text.contains("Not logged in>") ||
               text.contains("Successfully authenticated with Biometric Login", ignoreCase = true) ||
               text.contains("Successfully authenticated") ||
               (text.contains("Decrypted") && text.contains("record(s)")) ||
               (text.contains("Successfully authenticated") && 
                text.contains("Syncing") && 
                text.contains("Decrypted"))
    }
    
    private fun isCommandComplete(text: String): Boolean {
        return text.contains("My Vault>") || 
               text.contains("Keeper>") ||
               text.contains("Not logged in>")
    }
    
    private fun handleShellReady() {
        if (!shellReady.get()) {
            logger.info("Shell ready detected!")
            
            try {
                writer?.apply {
                    write("\n")
                    flush()
                }
                logger.debug("Sent newline to trigger prompt")
            } catch (e: Exception) {
                logger.debug("Error sending newline: ${e.message}")
            }
        }
    }
    
    private fun handleCommandComplete(execution: CommandExecution, fullOutput: String) {
        val result = extractCommandOutput(fullOutput, execution.commandText)
        
        logger.info("Command '${execution.commandText}' completed in ${System.currentTimeMillis() - execution.startTime}ms")
        logger.debug("Command result (${result.length} chars): ${result.take(200)}${if (result.length > 200) "..." else ""}")
        
        execution.future.complete(result)
        outputBuffer.setLength(0)
    }
    
    private fun extractCommandOutput(fullOutput: String, commandText: String): String {
        val lines = fullOutput.lines()
        
        var commandLineIndex = -1
        for (i in lines.indices) {
            if (lines[i].contains(commandText)) {
                commandLineIndex = i
                break
            }
        }
        
        if (commandLineIndex == -1) {
            return lines.filter { line ->
                !line.contains("My Vault>") && !line.contains("Keeper>") && !line.contains("Not logged in>")
            }.joinToString("\n").trim()
        }
        
        return lines.drop(commandLineIndex + 1)
            .filter { line ->
                !line.contains("My Vault>") && !line.contains("Keeper>") && !line.contains("Not logged in>")
            }
            .joinToString("\n").trim()
    }
    
    /**
     * Markers that mean Commander has fallen back to interactive auth
     * because the persistent-login token is missing/expired. Since our
     * stdin is a pipe, we cannot satisfy the password prompt — the
     * Commander process would hang until the (huge) startup timeout. Bail
     * fast instead and let the caller surface a proper "not logged in"
     * message.
     *
     * IMPORTANT: keep these tight. Commander prints
     * `Logging in to Keeper as <email>` during a *successful* persistent
     * login too, so we cannot key off that line. The ones below appear
     * only when Commander is actually blocked on stdin:
     *  - "Enter master password" — the literal prompt header
     *  - "GetPassWarning" / "getpass.py" — Python's getpass module warning
     *    that fires on every interactive password call against a pipe
     *  - "Password input may be echoed" — same getpass warning, alt phrasing
     */
    private val authRequiredMarkers = listOf(
        "Enter master password",
        "GetPassWarning",
        "getpass.py",
        "Password input may be echoed"
    )

    /**
     * Public read accessor for [authRequired]. Set by
     * [waitForShellInitialization] when Commander is sitting at a
     * password prompt. Use this to distinguish "shell crashed / CLI
     * missing" from "user just needs to `keeper login --persistent` once".
     */
    fun isAuthRequired(): Boolean = authRequired.get()

    private fun waitForShellInitialization(): Boolean {
        val startTime = System.currentTimeMillis()
        val timeoutMs = getShellInitTimeout()

        // Reset before every initialization attempt — the previous attempt
        // may have flipped this on, but the caller is now retrying with
        // (hopefully) a refreshed persistent-login config.
        authRequired.set(false)

        logger.info("Waiting for Keeper shell to be ready (${getTimeoutDescription()})...")
        logger.info("Process created successfully, PID: ${process?.pid()}")
        
        var lastProgressTime = startTime
        
        while (System.currentTimeMillis() - startTime < timeoutMs) {
            bufferLock.withLock {
                val currentOutput = outputBuffer.toString()

                // Short-circuit on Commander's interactive password prompt.
                // There's no point waiting the full timeout — without a TTY,
                // we can't possibly satisfy the prompt.
                if (authRequiredMarkers.any { currentOutput.contains(it, ignoreCase = true) }) {
                    logger.warn(
                        "Commander is asking for a master password (persistent login " +
                            "missing or expired). Bailing out fast; the user must run " +
                            "`keeper login --persistent` once in a terminal."
                    )
                    authRequired.set(true)
                    return false
                }

                if (isShellReady(currentOutput)) {
                    logger.info("Shell appears ready based on output content")
                    
                    try {
                        writer?.apply {
                            write("\n")
                            flush()
                        }
                        Thread.sleep(1000)
                        
                        val updatedOutput = outputBuffer.toString()
                        if (updatedOutput.contains("My Vault>") || updatedOutput.contains("Keeper>") || updatedOutput.contains("Not logged in>")) {
                            logger.info("Confirmed: Got prompt after sending newline")
                            outputBuffer.setLength(0)
                            return true
                        } else if (updatedOutput.contains("Successfully authenticated")) {
                            logger.info("Authentication successful, shell is ready even if still syncing")
                            outputBuffer.setLength(0)
                            return true
                        }
                    } catch (e: Exception) {
                        logger.warn("Error sending test newline", e)
                    }
                }
                
                // Show progress every 5 seconds
                val elapsed = System.currentTimeMillis() - startTime
                if (elapsed - lastProgressTime > 5_000L) {
                    val lastLines = currentOutput.lines().takeLast(2).joinToString(" | ")
                    logger.info("Still waiting (${elapsed/1000}s)... Process alive: ${process?.isAlive}, Last output: $lastLines")
                    lastProgressTime = elapsed
                }
            }
            
            // Check if process died
            if (process?.isAlive != true) {
                logger.error("Keeper shell process died during startup")
                return false
            }
            
            Thread.sleep(200)
        }
        
        // Timeout - show diagnostic info
        bufferLock.withLock {
            val output = outputBuffer.toString()
            logger.error("Timeout waiting for shell ready after ${timeoutMs}ms")
            logger.error("Process alive: ${process?.isAlive}")
            logger.error("Output buffer length: ${output.length}")
            logger.error("Last 500 chars of output: '${output.takeLast(500)}'")
        }
        
        return false
    }
    
    /**
     * Execute a command in the persistent shell
     */
    fun executeCommand(command: String, timeoutSeconds: Long = 30): String {
        // RETURN MOCK DATA IN TESTS
        if (isTestMode()) {
            logger.info("TEST MODE: Returning mock response for: $command")
            return when {
                command.contains("add-record") -> """{"record_uid": "test-record-123", "result": "success"}"""
                command.contains("list") -> """[{"record_uid": "test-1", "title": "Test Record"}]"""
                command.contains("generate") -> """[{"password": "TestPassword123!"}]"""
                else -> """{"result": "success", "message": "Test mode response"}"""
            }
        }
        
        commandLock.withLock {
            ensureShellRunning()
            
            val execution = CommandExecution(CompletableFuture(), command)
            currentCommand.set(execution)
            
            try {
                logger.info("Executing command verb: ${command.substringBefore(' ')} (length=${command.length})")

                bufferLock.withLock {
                    outputBuffer.setLength(0)
                }

                KeeperCliSafety.assertSingleLine(command)
                writer?.apply {
                    write(command)
                    write("\n")
                    flush()
                }
                
                val result = execution.future.get(timeoutSeconds, TimeUnit.SECONDS)
                return result.trim()
                
            } catch (e: Exception) {
                logger.error("Command execution failed: $command", e)
                throw RuntimeException("Command failed: ${e.message}", e)
            } finally {
                currentCommand.set(null)
            }
        }
    }
    
    /**
     * Check if shell is ready and responsive
     */
    fun isReady(): Boolean {
        return shellReady.get() && process?.isAlive == true
    }
    
    /**
     * Stop the shell gracefully
     */
    fun stopShell() {
        logger.info("Stopping persistent Keeper shell...")
        shellReady.set(false)
        
        try {
            writer?.apply {
                write("q\n")
                flush()
            }
            Thread.sleep(1000)
        } catch (e: Exception) {
            logger.debug("Error sending quit command", e)
        }
        
        cleanup()
    }
    
    // Private helper methods
    
    /**
     * Starts the shell if needed. Throws with a message the user can act on,
     * rather than returning false: [KeeperCliUnavailableException] passes through
     * unchanged, anything else becomes an [IllegalStateException].
     */
    private fun ensureShellRunning() {
        if (isReady()) {
            logger.debug("Shell already ready")
            return
        }
        logger.info("Shell not ready, starting on-demand due to user action...")
        val started = try {
            startShell()
        } catch (e: KeeperCliUnavailableException) {
            throw e
        } catch (e: RuntimeException) {
            logger.warn("Failed to start shell", e)
            throw IllegalStateException(e.message ?: SHELL_START_FAILED, e)
        }
        if (!started) throw IllegalStateException(SHELL_START_FAILED)
    }

    private const val SHELL_START_FAILED =
        "Could not start Keeper shell. Please ensure Keeper CLI is installed and you're authenticated."
    
    private fun cleanup() {
        try {
            readerThread?.interrupt()
            writer?.close()
            reader?.close()
            process?.destroyForcibly()
        } catch (e: Exception) {
            logger.debug("Error during cleanup", e)
        }
        
        process = null
        writer = null
        reader = null
        readerThread = null
        shellReady.set(false)
        
        bufferLock.withLock {
            outputBuffer.setLength(0)
        }
        
        logger.info("Cleanup completed")
    }
    
    /**
     * Get the last startup output for authentication detection
     */
    fun getLastStartupOutput(): String {
        return bufferLock.withLock {
            outputBuffer.toString()
        }
    }

    private data class ExternalResult(val exitCode: Int, val output: String)

    @Suppress("unused")
    private fun buildExternalKeeperCommand(vararg args: String): List<String> {
        // Example: "<active cli> biometric --status"
        return activeCli?.commandLine(*args) ?: (listOf("keeper") + args)
    }

    @Suppress("unused")
    private fun runExternalKeeperCommand(args: List<String>, timeoutSeconds: Long = 15): ExternalResult {
        return try {
            val p = ProcessBuilder(args).redirectErrorStream(true).start()
            val completed = p.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!completed) {
                p.destroyForcibly()
                ExternalResult(-1, "timeout")
            } else {
                val out = p.inputStream.bufferedReader().readText()
                ExternalResult(p.exitValue(), out)
            }
        } catch (e: Exception) {
            logger.debug("External command failed: ${e.message}")
            ExternalResult(-1, "error: ${e.message}")
        }
    }
}