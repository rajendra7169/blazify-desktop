package com.blazify.desktop.audio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import com.blazify.desktop.data.Levelling
import com.blazify.desktop.data.Listening
import uk.co.caprica.vlcj.player.component.AudioPlayerComponent

/**
 * Blazify Project (C) 2026
 * Licensed under GPL-3.0
 */

/**
 * Plays one track at a time.
 *
 * Built on a native audio component rather than a JVM media library, for one
 * concrete reason: the catalogue serves fragmented MP4, and the lighter options
 * refuse to open it at all. This one takes it as it comes.
 *
 * Every callback arrives on a native thread, so nothing here touches anything
 * beyond the state fields — those are observable, and the UI reads them.
 */
object AudioEngine {

    var position by mutableStateOf(0.0)      // seconds
        private set
    var duration by mutableStateOf(0.0)      // seconds
        private set
    var playing by mutableStateOf(false)
        private set
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    /** Called when a track reaches its end, so the queue can move on. */
    var onFinished: (() -> Unit)? = null

    /**
     * The player reports the time it has reached, but only every few hundred
     * milliseconds — enough to move a progress bar, nowhere near enough to
     * follow a line of a song. So the last report is kept with the moment it
     * arrived, and the time between reports is carried by the wall clock.
     *
     * The result is a position that moves continuously and is corrected by the
     * truth several times a second, rather than one that jumps.
     */
    private var anchor = 0.0
    private var anchoredAt = System.nanoTime()

    /**
     * When the player last said anything about where it was.
     *
     * The clock is interpolated between reports, which is what makes the bar
     * move smoothly — but it means that if the audio stops arriving and the
     * player goes quiet, the interpolation carries on inventing a position for
     * a song that is no longer playing. A counter that keeps counting through
     * silence is worse than one that stops: it says everything is fine.
     */
    private var lastHeardFrom = System.nanoTime()

    /** Whether this media has reported a position yet. */
    private var heardOnce = false

    /**
     * Whether the player is filling its buffer rather than playing.
     *
     * VLC announces "playing" as soon as it has accepted the media, which is
     * several seconds before a large file has enough of itself to make a sound.
     * The clock used to start at that announcement, so a long recording showed
     * a counter ticking over silence and then jumped back to zero when the
     * audio actually began. It is a real state and it has to be a real flag.
     */
    var buffering by mutableStateOf(false)
        private set

    /** True when the player has gone quiet while it was supposed to be playing. */
    var stalled by mutableStateOf(false)
        private set

    private fun anchorAt(seconds: Double) {
        heardOnce = true
        anchor = seconds
        anchoredAt = System.nanoTime()
        lastHeardFrom = System.nanoTime()
        stalled = false
        position = seconds
    }

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            while (true) {
                delay(40)
                if (!playing) continue

                // Nothing is judged until the player has reported a position at
                // least once for this media. Before that there is no silence to
                // measure — only a stream that has not started yet.
                if (!heardOnce) continue

                // Filling the buffer is not playing. The clock waits, and the
                // wait is not counted against it as silence either — the player
                // is working, it simply has nothing to play yet.
                if (buffering) {
                    lastHeardFrom = System.nanoTime()
                    continue
                }

                val quietFor = (System.nanoTime() - lastHeardFrom) / 1_000_000_000.0
                // Five seconds without a word. Reports arrive several times a
                // second when all is well, so this is not a slow machine — it
                // is a stream that has stopped arriving. Generous, because the
                // cost of being wrong is restarting a song that was fine.
                if (quietFor > 5.0) {
                    stalled = true
                    continue
                }

                val since = (System.nanoTime() - anchoredAt) / 1_000_000_000.0
                val guess = anchor + since * rate
                position = if (duration > 0) guess.coerceAtMost(duration) else guess
            }
        }
    }

    /**
     * Created lazily. Building it loads the native library, and doing that at
     * startup would slow the window down for someone who never presses play.
     */
    private val component: AudioPlayerComponent by lazy {
        useBundledLibrary()
        AudioPlayerComponent(uk.co.caprica.vlcj.factory.MediaPlayerFactory(*startup()))
            .also { it.mediaPlayer().events().addMediaPlayerEventListener(Listener) }
    }

    /**
     * What the player is told before it opens anything.
     *
     * These cannot be changed afterwards — they belong to the machinery rather
     * than to a track — so a change of mind about levelling takes effect on
     * the next launch. That is stated on the switch rather than hidden behind
     * it.
     */
    private fun startup(): Array<String> {
        val options = mutableListOf("--quiet")
        // The library calls itself a video player unless told otherwise, and a
        // Linux desktop remembers volume and mute by that kind of stream. Left
        // alone, this would share them with every other program built on it,
        // and muting one would silence the songs here on every later launch.
        options += "--role=music"
        if (Levelling.on) {
            // Evens out a quiet recording following a loud one, which is the
            // difference between an album that was mastered in 1975 and one
            // mastered last year. It works on what it hears rather than on
            // what the file claims, because most of what is played here
            // carries no loudness figure at all.
            options += "--audio-filter=normvol"
            options += "--norm-buff-size=20"
            options += "--norm-max-level=${Levelling.target}"
        }
        if (!Listening.startedNatural) {
            // The record player's rule: faster is higher. The library keeps a
            // song's key through a change of speed unless told not to, and it
            // can only be told when it starts.
            options += "--no-audio-time-stretch"
        }
        options += trustOptions()
        return options.toTypedArray()
    }

    /**
     * Point the player at the copy that travels with the application.
     *
     * The Windows install and the AppImage carry one. The .deb declares a
     * dependency instead and the package manager puts a shared copy where it
     * belongs, which is both smaller and more correct. Windows has no such
     * mechanism, and an AppImage is the file people reach for on a machine
     * nobody has prepared, so there the library ships inside and is found here.
     *
     * Silent when there's nothing bundled: running from source, or from the
     * .deb, the ordinary search finds the machine's own.
     */
    private fun useBundledLibrary() {
        runCatching {
            if (System.getProperty("os.name").orEmpty().startsWith("Windows")) useWindowsCopy() else useLinuxCopy()
        }
    }

    private fun useWindowsCopy() {
        val root = System.getProperty("compose.application.resources.dir") ?: return
        val folder = java.io.File(root, "vlc")
        if (!java.io.File(folder, "libvlc.dll").exists()) return

        com.sun.jna.NativeLibrary.addSearchPath("libvlc", folder.absolutePath)
        System.setProperty("jna.library.path", folder.absolutePath)

        // The decoders sit in a folder beside the library, and the library
        // is told where by the environment rather than by an argument.
        com.sun.jna.platform.win32.Kernel32.INSTANCE.SetEnvironmentVariable(
            "VLC_PLUGIN_PATH",
            java.io.File(folder, "plugins").absolutePath,
        )
    }

    /**
     * The AppImage's copy, used when the machine has none of its own.
     *
     * A copy the machine installed was built for that machine, gets its
     * updates, and is what has always played here, so it wins whenever it is
     * there. Only one copy can be loaded per run — once the library is open it
     * stays open — so the choice is made before anything is loaded, by looking
     * where the player library would look. BLAZIFY_VLC=bundled picks the
     * travelling copy anyway, for checking it on a machine that has both.
     */
    private fun useLinuxCopy() {
        // Set by the AppImage's launcher, and only there.
        val folder = System.getenv("BLAZIFY_AUDIO_DIR")?.let { java.io.File(it) } ?: return
        if (!java.io.File(folder, "libvlc.so.5").exists()) return
        val forced = System.getenv("BLAZIFY_VLC").equals("bundled", ignoreCase = true)
        if (!forced && machineHasLibrary()) return

        com.sun.jna.NativeLibrary.addSearchPath("vlc", folder.absolutePath)
        System.setProperty("jna.library.path", folder.absolutePath)
        uk.co.caprica.vlcj.binding.lib.LibC.INSTANCE.setenv(
            "VLC_PLUGIN_PATH",
            java.io.File(folder, "plugins").absolutePath,
            1,
        )
        usingBundledCopy = true
    }

    /** The folders the player library searches on Linux, in its own order. */
    private fun machineHasLibrary(): Boolean {
        val library = Regex("""libvlc\.so(?:\.\d+)*""")
        val core = Regex("""libvlccore\.so(?:\.\d+)*""")
        return listOf(
            "/usr/lib/x86_64-linux-gnu", "/usr/lib64", "/usr/local/lib64",
            "/usr/lib", "/usr/local/lib",
        ).any { dir ->
            val names = java.io.File(dir).list().orEmpty()
            names.any(library::matches) && names.any(core::matches)
        }
    }

    @Volatile private var usingBundledCopy = false

    /**
     * Where the travelling copy should look for the certificates that make a
     * secure link trustworthy, for every player that opens one.
     *
     * It was built expecting them in one file, where most distributions keep
     * them. Where that file is missing it is pointed at the folder the machine
     * keeps them in instead, so streams open rather than being refused as
     * untrusted. Nothing changes for the machine's own copy, which already
     * knows its way around.
     */
    internal fun trustOptions(): List<String> {
        if (!usingBundledCopy) return emptyList()
        if (java.io.File("/etc/ssl/certs/ca-certificates.crt").exists()) return emptyList()
        val folder = listOf("/etc/ssl/certs", "/etc/pki/tls/certs", "/etc/pki/ca-trust/extracted/pem")
            .firstOrNull { java.io.File(it).isDirectory } ?: return emptyList()
        return listOf("--gnutls-dir-trust=$folder")
    }

    /**
     * What to tell someone whose machine has no audio library at all, with the
     * one command that installs it on their kind of system.
     *
     * Only reachable from the .deb with its dependency removed, a plain folder
     * copy, or an AppImage whose own copy would not load. Windows always carries
     * its own, so there the answer is to install again.
     */
    fun missingAdvice(): String {
        if (System.getProperty("os.name").orEmpty().startsWith("Windows")) {
            return "Audio support is missing. Reinstall Blazify to put it back"
        }
        val release = runCatching { java.io.File("/etc/os-release").readLines() }.getOrDefault(emptyList())
        fun field(name: String) = release.firstOrNull { it.startsWith("$name=") }
            ?.substringAfter('=')?.trim('"')?.lowercase().orEmpty()
        val kinds = (field("ID") + " " + field("ID_LIKE")).split(' ').filter { it.isNotBlank() }
        val command = when {
            kinds.any { it in setOf("fedora", "rhel", "centos") } ->
                "sudo dnf install vlc (with RPM Fusion enabled for every format)"
            kinds.any { it in setOf("arch", "manjaro", "endeavouros") } -> "sudo pacman -S vlc"
            kinds.any { it.startsWith("opensuse") || it == "suse" } -> "sudo zypper install vlc"
            kinds.any { it in setOf("debian", "ubuntu", "linuxmint", "pop") } -> "sudo apt install vlc"
            else -> null
        }
        return if (command != null) {
            "Audio support is missing. Install VLC with: $command, then restart Blazify"
        } else {
            "Audio support is missing. Install VLC from your distribution's software centre, then restart Blazify"
        }
    }

    private const val INHERITED_MUTE_NS = 5_000_000_000L
    @Volatile private var startedAt = 0L

    private val player: MediaPlayer get() = component.mediaPlayer()

    private object Listener : MediaPlayerEventAdapter() {
        override fun playing(mediaPlayer: MediaPlayer) {
            playing = true
            loading = false
            // The clock starts being watched from here, not from when the media
            // was handed over. Fetching and opening a stream can take several
            // seconds, and counting that silence as a stall meant every song
            // was declared broken the instant it began.
            lastHeardFrom = System.nanoTime()
            stalled = false
            startedAt = System.nanoTime()
            unmute(mediaPlayer)
        }

        /**
         * Blazify's own mute is the volume at nothing, so a mute on the player
         * itself, right as a song starts, can only be one the system carried
         * over from earlier. Nothing in the app would show it or be able to
         * lift it. Later than that it is somebody using their desktop's mixer,
         * and it is left alone.
         */
        override fun muted(mediaPlayer: MediaPlayer, muted: Boolean) {
            if (muted && System.nanoTime() - startedAt < INHERITED_MUTE_NS) unmute(mediaPlayer)
        }

        // Not from inside the callback, which would deadlock the player.
        private fun unmute(mediaPlayer: MediaPlayer) {
            mediaPlayer.submit { runCatching { mediaPlayer.audio().setMute(false) } }
        }

        override fun paused(mediaPlayer: MediaPlayer) { playing = false }

        override fun stopped(mediaPlayer: MediaPlayer) {
            playing = false
        }

        override fun finished(mediaPlayer: MediaPlayer) {
            playing = false
            anchorAt(duration)
            // The callback arrives on a native thread and starting the next
            // track from inside it deadlocks the player, so hand it off.
            Thread { onFinished?.invoke() }.start()
        }

        override fun error(mediaPlayer: MediaPlayer) {
            loading = false
            playing = false
            error = "This track wouldn't play"
        }

        override fun lengthChanged(mediaPlayer: MediaPlayer, newLength: Long) {
            if (newLength > 0) duration = newLength / 1000.0
            // A reopened stream knows its length before it can be seeked; this
            // is the first moment the jump back will actually take.
            resumeAt?.let { target ->
                if (duration > 0) {
                    resumeAt = null
                    runCatching { player.controls().setPosition((target / duration).toFloat()) }
                    anchorAt(target)
                }
            }
        }

        override fun timeChanged(mediaPlayer: MediaPlayer, newTime: Long) {
            anchorAt(newTime / 1000.0)
        }

        override fun buffering(mediaPlayer: MediaPlayer, newCache: Float) {
            // Full means playing; anything less means waiting. Reported as a
            // percentage several times while a buffer fills.
            buffering = newCache < 100f
            lastHeardFrom = System.nanoTime()
            if (!buffering) {
                stalled = false
                // The clock carries on from wherever the audio actually is,
                // not from wherever the interpolation had wandered to.
                anchoredAt = System.nanoTime()
            }
        }
    }

    /** Whether the native library could be found. False means VLC isn't installed. */
    fun available(): Boolean = runCatching { component; true }.getOrDefault(false)

    /**
     * The library's own equaliser, if it's there.
     *
     * Handed out rather than wrapped: the bands and presets belong to whatever
     * version of the library is installed, and inventing our own list would
     * only be right until it changed.
     */
    fun equalizerApi(): uk.co.caprica.vlcj.factory.EqualizerApi? =
        runCatching { component.mediaPlayerFactory().equalizer() }.getOrNull()

    /** Attach a curve, or detach whatever is on. */
    fun applyEqualizer(curve: uk.co.caprica.vlcj.player.base.Equalizer?) {
        runCatching { player.audio().setEqualizer(curve) }
    }

    /**
     * Play from a point rather than the start.
     *
     * Used when a stream has to be opened again: the listener was three minutes
     * into something, and starting them at the beginning would be a worse
     * failure than the one being recovered from.
     */
    fun play(mrl: String, startAt: Double, userAgent: String? = null) {
        play(mrl, userAgent)
        if (startAt > 1.0) {
            resumeAt = startAt
        }
    }

    /** Where to jump to once the new stream reports a length. */
    private var resumeAt: Double? = null

    fun play(mrl: String, userAgent: String? = null) {
        error = null
        loading = true
        resumeAt = null
        heardOnce = false
        stalled = false
        buffering = false
        anchorAt(0.0)
        duration = 0.0
        rate = 1.0
        // Told who to claim to be. The catalogue ties a stream link to the kind
        // of device that asked for it and turns away anyone else — so fetching
        // it as the library's own default is a refusal, and a refusal here
        // looks exactly like a track that will not play.
        val options = buildList {
            userAgent?.let { add(":http-user-agent=$it") }
            // Enough held ahead that a hiccup on the line is not a silence.
            add(":network-caching=1500")
        }.toTypedArray()
        runCatching { player.media().play(mrl, *options) }
            .onFailure {
                loading = false
                error = it.message ?: "This track wouldn't play"
            }
    }

    fun toggle() {
        runCatching {
            if (player.status().isPlaying) player.controls().pause() else player.controls().play()
        }
        // Resuming counts on from here, not from whenever the last report was.
        anchorAt(position)
    }

    fun seek(fraction: Double) {
        val target = fraction.coerceIn(0.0, 1.0)
        // Marked as waiting before the jump, not after. A seek in a long
        // recording means the player throws away what it had and fetches from
        // somewhere else, and the second or two that takes is a wait like any
        // other — counting through it is what made the bar jump about.
        buffering = true
        runCatching { player.controls().setPosition(target.toFloat()) }
        // Moved now rather than waiting for the player to say so, or the
        // in-between would be spent counting up from where you just left.
        if (duration > 0) anchorAt(target * duration)
    }

    /**
     * Set the volume to where the slider is, and nothing cleverer.
     *
     * There was a curve here, put in to make equal movements of the pointer
     * sound like equal changes in loudness. The arithmetic was right and the
     * result was unusable: a fifth of the way along gave seven per cent of the
     * volume and a tenth gave two, so the bottom third of the slider did
     * nothing anybody could hear.
     *
     * A volume slider is not a place to be clever. Every mixer on every desktop
     * is linear, people already know what half way along one does, and being
     * right about psychoacoustics is worth nothing against a control that
     * appears to be broken.
     */
    fun setVolume(value: Double) {
        runCatching { player.audio().setVolume((value.coerceIn(0.0, 1.0) * 100).toInt()) }
    }

    /**
     * How fast it plays.
     *
     * Reset by the player itself on every new piece of audio, so it has to be
     * set again each time rather than once — which is why this is asked for
     * after handing over a track rather than when somebody chooses it.
     */
    fun setRate(rate: Float) {
        runCatching { player.controls().setRate(rate.coerceIn(0.5f, 3f)) }
        this.rate = rate.coerceIn(0.5f, 3f).toDouble()
    }

    /**
     * How fast the clock should run between the player's reports.
     *
     * At double speed a second of the wall clock is two seconds of the song,
     * and a clock that did not know would fall behind between reports and
     * jump forward at each one.
     */
    private var rate = 1.0

    fun stop() {
        runCatching { player.controls().stop() }
        playing = false
        anchorAt(0.0)
        duration = 0.0
    }
}
