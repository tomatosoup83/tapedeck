package dev.tapedeck.music;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Reads the now-playing state on Windows via GSMTC
 * ({@code Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager}).
 *
 * <p>Design notes:
 * <ul>
 *   <li><b>One long-lived Windows PowerShell 5.1 process</b>, mirroring macOS's
 *       {@code osascript} strategy. Spawning {@code powershell.exe} costs hundreds of
 *       milliseconds, whereas polling GSMTC in-memory inside an already-running process
 *       takes only a few milliseconds per tick and avoids native JNI/COM binaries.</li>
 *   <li><b>Explicitly Windows PowerShell 5.1 ({@code powershell.exe})</b>, never
 *       {@code pwsh.exe}: .NET 5+ removed built-in {@code ContentType=WindowsRuntime}
 *       projection, and PS 5.1 rejects {@code Register-ObjectEvent} on WinRT events.</li>
 *   <li><b>UTF-8 NDJSON over raw {@code Console.Out}</b>: setting
 *       {@code [Console]::OutputEncoding} prevents legacy OEM codepage corruption of
 *       non-ASCII titles, and writing directly avoids PowerShell's 80-column wrapping.</li>
 *   <li><b>Crash-safe child lifecycle</b>: the parent JVM PID is passed into the script so
 *       the helper exits automatically if Minecraft is killed abruptly, and a stdout
 *       watchdog restarts the helper if it ever wedges on a hung media session.</li>
 * </ul>
 */
public final class GsmtcSource implements NowPlayingSource {

	private static final Logger LOG = LoggerFactory.getLogger("tapedeck/gsmtc");

	private static final long SUPERVISOR_INTERVAL_MS = 2_000L;
	private static final long FAST_FAILURE_THRESHOLD_MS = 3_000L;
	private static final long MAX_BACKOFF_MS = 30_000L;
	private static final long REPEAT_LOG_INTERVAL_MS = 30_000L;
	private static final long MIN_WATCHDOG_MS = 15_000L;
	private static final int MAX_TRANSIENT_CHANGING_POLLS = 1;

	/**
	 * Long-lived PowerShell 5.1 bridge. Emits one UTF-8 JSON line per poll:
	 * {@code {"type":"sessions","nowMs":...,"sessions":[...]}},
	 * {@code {"type":"unavailable","message":"..."}}, or
	 * {@code {"type":"error","message":"..."}}.
	 *
	 * <p>{@code __POLL_MS__} and {@code __PARENT_PID__} are substituted before launch.
	 */
	private static final String SCRIPT = """
			$ErrorActionPreference = 'Stop'
			$ProgressPreference = 'SilentlyContinue'
			[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
			$pollMs = __POLL_MS__
			$parentPid = __PARENT_PID__

			function Emit($obj) {
			  [Console]::Out.WriteLine(($obj | ConvertTo-Json -Compress -Depth 5))
			  [Console]::Out.Flush()
			}

			try {
			  Add-Type -AssemblyName System.Runtime.WindowsRuntime
			  $null = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager, Windows.Media.Control, ContentType=WindowsRuntime]
			  $null = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties, Windows.Media.Control, ContentType=WindowsRuntime]
			} catch {
			  Emit @{ type = 'unavailable'; message = "Windows GSMTC WinRT APIs unavailable (requires Windows 10 1809+ with Media Feature Pack): $($_.Exception.Message)" }
			  exit 0
			}

			$asTask = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
			  $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'
			})[0]

			function Await($op, $t, $ms) {
			  $task = $asTask.MakeGenericMethod($t).Invoke($null, @($op))
			  if (-not $task.Wait($ms)) { return $null }
			  return $task.Result
			}

			$mgrType = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager]
			$propsType = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties]
			try {
			  $mgr = Await ($mgrType::RequestAsync()) $mgrType 5000
			  if ($null -eq $mgr) {
			    Emit @{ type = 'unavailable'; message = 'Timed out requesting Windows media session manager' }
			    exit 0
			  }
			} catch {
			  Emit @{ type = 'unavailable'; message = "Cannot access Windows media sessions: $($_.Exception.Message)" }
			  exit 0
			}

			$minEpoch = [DateTimeOffset]::new(1971, 1, 1, 0, 0, 0, [TimeSpan]::Zero)

			while ($true) {
			  if ($parentPid -gt 0) {
			    $proc = $null
			    try {
			      $proc = [System.Diagnostics.Process]::GetProcessById($parentPid)
			      if ($proc.HasExited) { break }
			    } catch {
			      break
			    } finally {
			      if ($null -ne $proc) { $proc.Dispose() }
			    }
			  }

			  try {
			    $cur = $mgr.GetCurrentSession()
			    $curId = if ($null -ne $cur) { [string]$cur.SourceAppUserModelId } else { '' }
			    $items = New-Object System.Collections.ArrayList

			    foreach ($s in @($mgr.GetSessions())) {
			      if ($null -eq $s) { continue }
			      try {
			        $appId = [string]$s.SourceAppUserModelId
			        if ([string]::IsNullOrWhiteSpace($appId)) { continue }
			        $info = $s.GetPlaybackInfo()
			        $tl = $s.GetTimelineProperties()
			        $props = Await ($s.TryGetMediaPropertiesAsync()) $propsType 1500

			        $status = if ($null -ne $info) { [string]$info.PlaybackStatus } else { 'Stopped' }
			        $rate = if ($null -ne $info -and $null -ne $info.PlaybackRate) { [double]$info.PlaybackRate } else { 1.0 }

			        $startMs = 0L; $endMs = 0L; $posMs = 0L; $updatedMs = 0L
			        if ($null -ne $tl) {
			          $startMs = [long][Math]::Round($tl.StartTime.TotalMilliseconds)
			          $endMs = [long][Math]::Round($tl.EndTime.TotalMilliseconds)
			          $posMs = [long][Math]::Round($tl.Position.TotalMilliseconds)
			          if ($tl.LastUpdatedTime -gt $minEpoch) {
			            $updatedMs = [long]$tl.LastUpdatedTime.ToUnixTimeMilliseconds()
			          }
			        }

			        $null = $items.Add([ordered]@{
			          appId       = $appId
			          isCurrent   = ($appId -eq $curId)
			          status      = $status
			          title       = if ($null -ne $props -and $null -ne $props.Title) { [string]$props.Title } else { '' }
			          artist      = if ($null -ne $props -and $null -ne $props.Artist) { [string]$props.Artist } else { '' }
			          album       = if ($null -ne $props -and $null -ne $props.AlbumTitle) { [string]$props.AlbumTitle } else { '' }
			          albumArtist = if ($null -ne $props -and $null -ne $props.AlbumArtist) { [string]$props.AlbumArtist } else { '' }
			          startMs     = $startMs
			          endMs       = $endMs
			          posMs       = $posMs
			          updatedMs   = $updatedMs
			          rate        = $rate
			        })
			      } catch {
			        continue
			      }
			    }

			    Emit ([ordered]@{
			      type     = 'sessions'
			      nowMs    = [long][DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
			      sessions = @($items.ToArray())
			    })
			  } catch [System.IO.IOException] {
			    break
			  } catch {
			    try { Emit @{ type = 'error'; message = [string]$_.Exception.Message } } catch { break }
			  }

			  Start-Sleep -Milliseconds $pollMs
			}
			""";

	private final TapedeckConfig config;
	private final String powershellPath;
	private final long watchdogTimeoutMs;
	private final AtomicReference<NowPlayingInfo> current =
			new AtomicReference<>(NowPlayingInfo.unavailable(""));
	private final Object lifecycleLock = new Object();
	private final Object stderrLock = new Object();
	private final StringBuilder stderrTail = new StringBuilder();
	private final AtomicLong pollsSeen = new AtomicLong();

	private volatile Process child;
	private volatile Thread supervisor;
	private volatile boolean running;
	private volatile boolean permanentlyUnavailable;
	private volatile int consecutiveFastFailures;
	private volatile long restartNotBefore;
	private volatile long lastOutputMillis;
	private volatile String selectedId;
	private volatile List<GsmtcSession> latestSessions = List.of();
	private int consecutiveChangingPolls;

	private String lastLoggedMessage = "";
	private long lastLogMillis;

	public GsmtcSource(TapedeckConfig config) {
		this.config = config;
		this.powershellPath = resolvePowerShellPath();
		this.watchdogTimeoutMs = Math.max(MIN_WATCHDOG_MS, config.pollMillis() * 5L);
	}

	@Override
	public void start() {
		synchronized (lifecycleLock) {
			if (running) {
				return;
			}
			running = true;
		}
		supervisor = spawnDaemon("tapedeck-gsmtc-supervisor", this::supervise);
	}

	@Override
	public NowPlayingInfo snapshot() {
		return current.get();
	}

	@Override
	public void close() {
		running = false;
		Thread thread = supervisor;
		if (thread != null) {
			thread.interrupt();
		}
		stopChild();
		LOG.info("[tapedeck] Windows GSMTC bridge stopped");
	}

	// ------------------------------------------------------------------ lifecycle

	private void supervise() {
		LOG.info("[tapedeck] Windows GSMTC bridge starting (poll every {} ms)", config.pollMillis());

		while (running && !permanentlyUnavailable) {
			try {
				long now = System.currentTimeMillis();
				Process active = child;

				if (active != null && active.isAlive()) {
					long lastOut = lastOutputMillis;
					if (lastOut > 0L && now - lastOut > watchdogTimeoutMs) {
						reportOnce("Windows GSMTC helper became unresponsive; restarting");
						stopChild();
					}
					Thread.sleep(SUPERVISOR_INTERVAL_MS);
					continue;
				}

				long waitFor = restartNotBefore - now;
				if (waitFor > 0L) {
					Thread.sleep(Math.min(waitFor, SUPERVISOR_INTERVAL_MS));
					continue;
				}

				synchronized (lifecycleLock) {
					if (running && !permanentlyUnavailable && (child == null || !child.isAlive())) {
						startChild();
					}
				}
				Thread.sleep(SUPERVISOR_INTERVAL_MS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return;
			} catch (Exception e) {
				LOG.warn("[tapedeck] GSMTC supervisor error", e);
				sleepQuietly(SUPERVISOR_INTERVAL_MS);
			}
		}
	}

	private void startChild() {
		clearStderr();
		String encoded = encodeCommand(buildScript(config.pollMillis(), ProcessHandle.current().pid()));

		Process process;
		try {
			process = new ProcessBuilder(
					powershellPath,
					"-NoProfile",
					"-NonInteractive",
					"-InputFormat", "None",
					"-OutputFormat", "Text",
					"-WindowStyle", "Hidden",
					"-ExecutionPolicy", "Bypass",
					"-EncodedCommand", encoded)
					.redirectErrorStream(false)
					.start();
		} catch (IOException e) {
			consecutiveFastFailures++;
			restartNotBefore = System.currentTimeMillis() + backoffMillis();
			String detail = "Could not launch Windows PowerShell (" + powershellPath + "): "
					+ e.getMessage();
			publishQuietly(NowPlayingInfo.unavailable(detail));
			reportOnce(detail);
			return;
		}

		long startedAt = System.currentTimeMillis();
		lastOutputMillis = startedAt;
		child = process;

		drainStderr(process);
		spawnDaemon("tapedeck-gsmtc-reader", () -> readLoop(process));
		spawnDaemon("tapedeck-gsmtc-reaper", () -> reap(process, startedAt));
		LOG.debug("[tapedeck] spawned Windows GSMTC helper (pid {})", process.pid());
	}

	private void readLoop(Process process) {
		try (BufferedReader in = new BufferedReader(
				new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
			String line;
			while (running && (line = in.readLine()) != null) {
				lastOutputMillis = System.currentTimeMillis();
				if (line.isBlank() || !line.startsWith("{")) {
					continue;
				}
				handleLine(line);
			}
		} catch (IOException e) {
			LOG.debug("[tapedeck] GSMTC reader stopped", e);
		} finally {
			clearChild(process);
		}
	}

	private void reap(Process process, long startedAt) {
		try {
			process.waitFor();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return;
		}
		clearChild(process);

		if (!running || permanentlyUnavailable) {
			return;
		}

		if (System.currentTimeMillis() - startedAt < FAST_FAILURE_THRESHOLD_MS) {
			consecutiveFastFailures++;
			restartNotBefore = System.currentTimeMillis() + backoffMillis();
			String stderr = readStderr();
			reportOnce(stderr.isBlank()
					? "Windows GSMTC helper exited immediately (code " + process.exitValue() + ")"
					: stderr);
		} else {
			consecutiveFastFailures = 0;
			restartNotBefore = 0L;
		}
	}

	private void stopChild() {
		Process process;
		synchronized (lifecycleLock) {
			process = child;
			child = null;
		}
		if (process == null) {
			return;
		}
		process.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
		process.destroy();
		try {
			if (!process.waitFor(500L, TimeUnit.MILLISECONDS)) {
				process.destroyForcibly();
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			process.destroyForcibly();
		}
	}

	private void clearChild(Process process) {
		synchronized (lifecycleLock) {
			if (child == process) {
				child = null;
			}
		}
	}

	private long backoffMillis() {
		int failures = consecutiveFastFailures;
		if (failures <= 0) {
			return 0L;
		}
		return Math.min(MAX_BACKOFF_MS, 1_000L << Math.min(failures - 1, 5));
	}

	// --------------------------------------------------------------------- parsing

	private void handleLine(String line) {
		GsmtcSession.PollFrame frame;
		try {
			frame = GsmtcSession.parseFrame(line);
		} catch (RuntimeException e) {
			LOG.debug("[tapedeck] unparseable GSMTC line: {}", e.toString());
			return;
		}

		switch (frame.type()) {
			case SESSIONS -> applySessions(frame.sessions(), frame.nowEpochMs());
			case UNAVAILABLE -> {
				permanentlyUnavailable = true;
				latestSessions = List.of();
				selectedId = null;
				publishQuietly(NowPlayingInfo.unavailable(frame.message()));
				LOG.warn("[tapedeck] {}", frame.message());
			}
			case ERROR -> reportOnce("GSMTC poll error: " + frame.message());
		}
	}

	private void applySessions(List<GsmtcSession> sessions, long nowEpochMs) {
		pollsSeen.incrementAndGet();
		latestSessions = List.copyOf(sessions);

		GsmtcSession best = PlayerElection.choose(sessions, selectedId, config);
		if (best == null) {
			consecutiveChangingPolls = 0;
			selectedId = null;
			publishQuietly(NowPlayingInfo.unavailable(""));
			return;
		}

		selectedId = best.appId();

		// Windows GSMTC briefly emits PlaybackStatus=Changing between tracks; hold the
		// previous snapshot for one poll so the HUD does not fade out and back in on skips.
		if (best.changing()) {
			consecutiveChangingPolls++;
			if (consecutiveChangingPolls <= MAX_TRANSIENT_CHANGING_POLLS && current.get().hasTrack()) {
				return;
			}
		} else {
			consecutiveChangingPolls = 0;
		}

		NowPlayingInfo next = best.toNowPlayingInfo(nowEpochMs);
		if (next.hasTrack()) {
			current.set(next);
		} else {
			publishQuietly(next);
		}
	}

	// ------------------------------------------------------------------- utilities

	static String buildScript(long pollMillis, long parentPid) {
		long clampedPoll = Math.max(250L, pollMillis);
		return SCRIPT
				.replace("__POLL_MS__", Long.toString(clampedPoll))
				.replace("__PARENT_PID__", Long.toString(Math.max(0L, parentPid)));
	}

	static String encodeCommand(String script) {
		return Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
	}

	/** Prefers the explicit Windows PowerShell 5.1 path over whatever {@code PATH} resolves. */
	static String resolvePowerShellPath() {
		String systemRoot = System.getenv("SystemRoot");
		if (systemRoot != null && !systemRoot.isBlank()) {
			Path candidate = Path.of(systemRoot, "System32", "WindowsPowerShell", "v1.0",
					"powershell.exe");
			if (Files.isRegularFile(candidate)) {
				return candidate.toString();
			}
		}
		return "powershell.exe";
	}

	private void publishQuietly(NowPlayingInfo info) {
		NowPlayingInfo previous = current.get();
		if (previous.state() != info.state() || !previous.detail().equals(info.detail())) {
			current.set(info);
		}
	}

	private void reportOnce(String message) {
		long now = System.currentTimeMillis();
		synchronized (stderrLock) {
			if (message.equals(lastLoggedMessage) && now - lastLogMillis < REPEAT_LOG_INTERVAL_MS) {
				return;
			}
			lastLoggedMessage = message;
			lastLogMillis = now;
		}
		LOG.warn("[tapedeck] {}", message);
	}

	private void drainStderr(Process process) {
		spawnDaemon("tapedeck-gsmtc-stderr", () -> {
			try (BufferedReader in = new BufferedReader(
					new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
				String line;
				while ((line = in.readLine()) != null) {
					appendStderr(line);
				}
			} catch (IOException e) {
				LOG.trace("[tapedeck] GSMTC stderr drain ended", e);
			}
		});
	}

	private void appendStderr(String line) {
		String trimmed = line.trim();
		if (trimmed.isEmpty()) {
			return;
		}
		synchronized (stderrLock) {
			if (!stderrTail.isEmpty()) {
				stderrTail.append(" | ");
			}
			stderrTail.append(trimmed);
			if (stderrTail.length() > 600) {
				stderrTail.delete(0, stderrTail.length() - 600);
			}
		}
	}

	private String readStderr() {
		synchronized (stderrLock) {
			return stderrTail.toString();
		}
	}

	private void clearStderr() {
		synchronized (stderrLock) {
			stderrTail.setLength(0);
		}
	}

	private static Thread spawnDaemon(String name, Runnable body) {
		Thread thread = new Thread(body, name);
		thread.setDaemon(true);
		thread.start();
		return thread;
	}

	private static void sleepQuietly(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	@Override
	public List<String> diagnostics() {
		Process process = child;
		String stderr = readStderr();
		List<String> lines = new ArrayList<>();
		lines.add("powershell: " + powershellPath);
		lines.add("helper alive: " + (process != null && process.isAlive()));
		lines.add("available: " + !permanentlyUnavailable);
		lines.add("selected: " + (selectedId == null ? "(none)" : selectedId));
		for (GsmtcSession session : latestSessions) {
			lines.add("session " + session.describe());
		}
		lines.add("polls: " + pollsSeen.get() + ", fast failures: " + consecutiveFastFailures);
		lines.add("stderr: " + (stderr.isBlank() ? "(empty)" : stderr));
		return lines;
	}
}
