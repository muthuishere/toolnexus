using System.Reflection;
using System.Security.Cryptography;

namespace Toolnexus.CodeRuntime;

/// <summary>
/// The shared, dependency-free engine driver. Its single source is <c>conformance/code-runtime/driver.mjs</c>,
/// embedded by link (see the csproj), so there is no second copy to drift; <c>DriverSha256</c> is what the tests
/// compare with the canonical file's hash.
/// </summary>
public static class Driver
{
    private const string ResourceName = "Toolnexus.code-runtime.driver.mjs";

    private static readonly Lazy<byte[]> Bytes = new(() =>
    {
        using var s = typeof(Driver).Assembly.GetManifestResourceStream(ResourceName)
            ?? throw new InvalidOperationException("toolnexus: embedded driver.mjs is missing from the assembly");
        using var ms = new MemoryStream();
        s.CopyTo(ms);
        return ms.ToArray();
    });

    /// <summary>The hex sha256 of the embedded driver.</summary>
    public static string Sha256() => Convert.ToHexString(SHA256.HashData(Bytes.Value)).ToLowerInvariant();

    /// <summary>A copy of the embedded driver's bytes.</summary>
    public static byte[] Source() => (byte[])Bytes.Value.Clone();

    /// <summary>Writes the embedded driver to &lt;stateDir&gt;/driver-&lt;sha256&gt;.mjs (atomically, once) and returns its
    /// path. The engine is run by path so stdin stays free for the protocol.</summary>
    public static string Ensure(string? stateDir = null)
    {
        if (string.IsNullOrEmpty(stateDir)) stateDir = Ledger.StateDir();
        Directory.CreateDirectory(stateDir);
        var hash = Sha256();
        var path = Path.Combine(stateDir, "driver-" + hash + ".mjs");
        if (File.Exists(path))
        {
            try { if (Convert.ToHexString(SHA256.HashData(File.ReadAllBytes(path))).ToLowerInvariant() == hash) return path; } catch { /* rewrite */ }
        }
        var tmp = Path.Combine(stateDir, ".tmp-" + Guid.NewGuid().ToString("N"));
        File.WriteAllBytes(tmp, Bytes.Value);
        File.Move(tmp, path, overwrite: true);
        return path;
    }
}
