package com.batterysaver.service;

import com.batterysaver.util.ExeName;

import java.util.Locale;
import java.util.Set;

/**
 * DETERMINISTIC, GAMING-SAFE throttling policy.
 *
 * Pure, side-effect-free decision logic. Given facts about a process and the
 * current system context, decide whether it is safe to apply Windows EcoQoS
 * (Efficiency Mode / EXECUTION_SPEED throttling). No native calls happen here,
 * so the entire policy is unit-testable and the answer is identical for the
 * same inputs - no hidden state, no ordering surprises.
 *
 * The contract is conservative: ANY doubt resolves to "do not throttle".
 * Failing to save a little battery is always cheaper than degrading a game,
 * breaking audio, stalling a shell, or touching a system process. This never
 * touches kernel-mode code; it only gates a documented user-mode API
 * (SetProcessInformation + ProcessPowerThrottling) on safe processes.
 *
 * Never throttled:
 *  - the app itself (own PID, own exe names, own process tree parents we'd share)
 *  - PID 0 (System Idle) and PID 4 (System)
 *  - session-0 / non-interactive processes (services)
 *  - processes whose executable name cannot be determined ("unknown process")
 *  - the foreground process, its exe-name siblings, and its entire process tree
 *  - any process owning a visible, non-minimized top-level window
 *  - anything matching the protected/shell/anti-cheat/audio/etc. list
 *  - any process the user has excluded
 *  - ANY process at all while a fullscreen game / presentation / busy session
 *    is active (gaming-safe mode): nothing to gain, performance to lose
 */
public final class SafetyPolicy {

    private SafetyPolicy() {}

    /**
     * Built-in protected process names (lowercased exe names). Core Windows
     * shell/compositor, session/critical services, audio, input, console
     * infrastructure, known anti-cheat, GPU vendors, screen capture, voice,
     * peripheral software, game launchers, and this app. Conservative by design.
     */
    public static final Set<String> PROTECTED_PROCESSES = Set.of(
            // This app (also matched by PID); names cover dev + packaged runs
            "windowsbatterysaver.exe", "pacekiln.exe", "pacekiln", "wbs.exe", "wbs", "batterysaver.exe",
            "java.exe", "javaw.exe",
            // Idle + kernel + critical session processes (can't be opened anyway; belt + braces)
            "system", "system idle process", "registry", "memory compression",
            "smss.exe", "csrss.exe", "wininit.exe", "winlogon.exe", "services.exe",
            "lsass.exe", "lsaiso.exe", "svchost.exe", "dwm.exe", "fontdrvhost.exe",
            "winmgmt.exe", "wmiprvse.exe", "audiodg.exe",
            // Shell / compositor / start menu / search / tray infra
            "explorer.exe", "sihost.exe", "searchhost.exe", "searchindexer.exe",
            "startmenuexperiencehost.exe", "shellexperiencehost.exe",
            "applicationframehost.exe", "textinputhost.exe", "ctfmon.exe",
            "runtimebroker.exe", "taskhostw.exe", "taskmgr.exe",
            "systemsettings.exe", "securityhealthservice.exe", "securityhealthsystray.exe",
            // Console infrastructure (throttling stalls pipe I/O)
            "conhost.exe", "openconsole.exe", "windowsterminal.exe", "cmd.exe", "powershell.exe", "pwsh.exe",
            // Input / peripherals (throttling causes cursor/audio lag)
            "logioptionsplus.exe", "logioptionsplus_agent.exe", "lghub.exe", "lghub_agent.exe",
            // Screen capture / streaming / recording
            "obs64.exe", "obs32.exe", "obs.exe",
            // Voice / comms (audio stutter)
            "discord.exe",
            // Taskbar enhancers known to destabilize when throttled
            "startallback.exe", "explorerpatcher.exe", "explorerpatcher.amd64.dll",
            // Anti-cheat (NEVER touch; some flag throttling as tampering)
            "easyanticheat.exe", "easyanticheat_eos.exe", "eac.exe", "eaclauncher.exe",
            "beservice.exe", "beservice_x64.exe", "bedaisy.exe", "battleye.exe", "beclient_x64.exe",
            "start_protected_game.exe", "vanguard.exe", "vgc.exe", "vgtray.exe",
            "faceit.exe", "faceitclient.exe", "faceitservice.exe",
            "gameguard.des", "npggnt.des", "gamemon.des", "gamemon64.des",
            "punkbuster.exe", "pnkbstr.exe", "pnkbstr1.exe", "pnkbstr2.exe",
            "gamingservices.exe", "gamingservicesnet.exe",
            // GPU vendors / display
            "nvidia share.exe", "nvcontainer.exe", "nvdisplay.container.exe", "nvidia website enhancements.exe",
            "amdow.exe", "radeonsoftware.exe", "amdrsserv.exe", "cncmd.exe",
            // Steam / launchers overlays that must stay responsive
            "steam.exe", "steamwebhelper.exe", "steamservice.exe", "gameoverlayui.exe"
    );

    /** Facts about one candidate process. */
    public record ProcessFacts(
            long pid,
            String exeName,      // lowercased bare name; "" or null = unknown
            int sessionId,       // -1 unknown; 0 = session-0 service
            boolean sessionKnown,
            boolean inForegroundTree,
            boolean hasVisibleWindow,
            boolean protectedName
    ) {}

    /** System-wide context for the decision. */
    public record Context(
            long selfPid,
            String selfExeName,
            long foregroundPid,
            String foregroundExeName,
            boolean gamingFullscreen,   // fullscreen D3D / presentation / busy
            Set<String> userExclusions, // lowercased exe names the user added
            int selfSessionId           // -1 unknown; otherwise only this session may throttle
    ) {
        public Context {
            if (userExclusions == null) userExclusions = Set.of();
            if (selfExeName == null) selfExeName = "";
            if (foregroundExeName == null) foregroundExeName = "";
        }

        /** Legacy constructor without session identity (selfSessionId unknown). */
        public Context(long selfPid, String selfExeName, long foregroundPid, String foregroundExeName,
                       boolean gamingFullscreen, Set<String> userExclusions) {
            this(selfPid, selfExeName, foregroundPid, foregroundExeName, gamingFullscreen, userExclusions, -1);
        }
    }

    /**
     * True only when it is safe AND useful to throttle. Pure + deterministic.
     */
    public static boolean shouldThrottle(ProcessFacts p, Context ctx) {
        if (p == null || ctx == null) return false;

        // Gaming-safe mode: when a fullscreen game / presentation / busy session
        // is active, throttle nothing at all.
        if (ctx.gamingFullscreen()) return false;

        long pid = p.pid();

        // Never touch idle/system processes or invalid pids.
        if (pid <= 4) return false;

        // Never throttle ourselves.
        if (pid == ctx.selfPid()) return false;

        // Unknown process name -> never throttle (fail-safe).
        String exe = p.exeName();
        if (ExeName.isUnknown(exe)) return false;
        String name = exe.toLowerCase(Locale.ROOT);

        // Never throttle our own exe (covers sibling instances/dev runs).
        if (!ctx.selfExeName().isEmpty() && name.equals(ctx.selfExeName())) return false;

        // F-7: require a KNOWN interactive session; never throttle session-0/services
        // or another session. Unknown session -> don't throttle (fail-safe).
        if (!p.sessionKnown()) return false;
        if (p.sessionId() == 0) return false;
        if (ctx.selfSessionId() >= 0 && p.sessionId() != ctx.selfSessionId()) return false;

        // Foreground process + exe-name siblings + whole tree -> never throttle.
        if (pid == ctx.foregroundPid()) return false;
        if (!ctx.foregroundExeName().isEmpty() && name.equals(ctx.foregroundExeName())) return false;
        if (p.inForegroundTree()) return false;

        // Any process owning a visible, non-minimized window -> never throttle.
        if (p.hasVisibleWindow()) return false;

        // Built-in protected list.
        if (p.protectedName() || PROTECTED_PROCESSES.contains(name)) return false;

        // User exclusions.
        if (ctx.userExclusions().contains(name)) return false;

        return true;
    }

    /** Convenience: normalize a user-entered exclusion to lowercase bare name. */
    public static String normalizeExclusion(String s) {
        if (s == null) return "";
        String value = s.trim();
        if (value.isEmpty()) return "";
        String name = com.batterysaver.util.ExeName.extract(value);
        return (name.isEmpty() ? value : name).toLowerCase(Locale.ROOT);
    }
}
