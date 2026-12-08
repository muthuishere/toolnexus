using Toolnexus.CodeRuntime;

// usage: FakeCodeHost <node|bun> <stateDir>
// Opens a real session, prints its child's pid, then blocks until killed.
var engine = args[0];
var stateDir = args[1];
var rt = CodeRuntimes.New(engine, new RuntimeConfig { StateDir = stateDir });
await rt.OpenAsync(null, new SessionOptions { Id = "fake-host-session" });
var procs = Ledger.ListProcs(stateDir);
Console.WriteLine(procs[0].Pid);
Console.Out.Flush();
Thread.Sleep(Timeout.Infinite);
