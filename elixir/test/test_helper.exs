# Tests never touch the real toolnexus state directory: a runtime creation sweep there would
# reap children of real hosts on the machine.
tmp = Path.join(System.tmp_dir!(), "toolnexus-test-state-" <> Integer.to_string(System.unique_integer([:positive])))
File.mkdir_p!(tmp)
System.put_env("TOOLNEXUS_STATE_DIR", tmp)

ExUnit.start()
