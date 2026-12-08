package io.github.muthuishere.toolnexus.coderuntime;

import java.util.List;

/** Test helper: a host JVM that opens a real session, prints its child's pid and blocks until it is killed. */
public final class FakeHost {
    private FakeHost() {}

    public static void main(String[] args) throws Exception {
        String dir = args[0];
        CodeRuntime rt = CodeRuntimes.create(args[1], new Config().stateDir(dir));
        rt.open(List.of(), new SessionOptions().id("fake-host-session"));
        System.out.println(ProcessLedger.list(dir).get(0).entry().pid());
        System.out.flush();
        Thread.sleep(Long.MAX_VALUE);
    }
}
