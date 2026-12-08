using System.Diagnostics;
using System.Globalization;
using System.Runtime.InteropServices;

namespace Toolnexus.CodeRuntime;

/// <summary>Process facts the ledger needs: start time (the pid-reuse guard), liveness and signals.
/// POSIX is the verified platform; Windows is unrun (SPEC §8D) and falls back to <see cref="Process"/>.</summary>
internal static class Native
{
    [DllImport("libc", SetLastError = true, EntryPoint = "kill")]
    private static extern int PosixKill(int pid, int sig);

    private const int SIGTERM = 15;
    private const int SIGKILL = 9;
    private const int EPERM = 1;

    /// <summary>The OS start time of <paramref name="pid"/> normalised to UTC "yyyy-MM-ddTHH:mm:ssZ", from
    /// <c>ps -o lstart=</c> (LC_ALL=C, second resolution) exactly as the Go reference records it, so a Go
    /// <c>procs reap</c> reads this port's entries and the other way round. Null when the process does not exist
    /// or cannot be read.</summary>
    public static string? ProcStartTime(int pid)
    {
        if (OperatingSystem.IsWindows())
        {
            try { using var p = Process.GetProcessById(pid); return p.StartTime.ToUniversalTime().ToString(Ledger.TimeFormat, CultureInfo.InvariantCulture); }
            catch { return null; }
        }
        try
        {
            var psi = new ProcessStartInfo("ps") { RedirectStandardOutput = true, RedirectStandardError = true, UseShellExecute = false };
            psi.ArgumentList.Add("-o");
            psi.ArgumentList.Add("lstart=");
            psi.ArgumentList.Add("-p");
            psi.ArgumentList.Add(pid.ToString(CultureInfo.InvariantCulture));
            psi.Environment["LC_ALL"] = "C";
            psi.Environment["LANG"] = "C";
            using var p = Process.Start(psi)!;
            var text = p.StandardOutput.ReadToEnd();
            p.StandardError.ReadToEnd();
            p.WaitForExit();
            var s = string.Join(" ", text.Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries));
            if (s.Length == 0) return null;
            if (DateTime.TryParseExact(s, "ddd MMM d HH:mm:ss yyyy", CultureInfo.InvariantCulture, DateTimeStyles.None, out var local))
                return TimeZoneInfo.ConvertTimeToUtc(DateTime.SpecifyKind(local, DateTimeKind.Unspecified), TimeZoneInfo.Local)
                    .ToString(Ledger.TimeFormat, CultureInfo.InvariantCulture);
            return s;
        }
        catch { return null; }
    }

    public static bool PidAlive(int pid)
    {
        if (pid <= 0) return false;
        if (OperatingSystem.IsWindows())
        {
            try { using var p = Process.GetProcessById(pid); return !p.HasExited; }
            catch { return false; }
        }
        if (PosixKill(pid, 0) == 0) return true;
        return Marshal.GetLastWin32Error() == EPERM;
    }

    public static void Terminate(int pid)
    {
        if (OperatingSystem.IsWindows()) { ForceKill(pid); return; }
        PosixKill(pid, SIGTERM);
    }

    public static void ForceKill(int pid)
    {
        if (OperatingSystem.IsWindows())
        {
            try { using var p = Process.GetProcessById(pid); p.Kill(); } catch { /* gone */ }
            return;
        }
        PosixKill(pid, SIGKILL);
    }
}
