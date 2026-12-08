// Test helper: starts the driver and prints its pid, then idles until killed.
import { spawn } from "node:child_process";
const p = spawn(process.argv[2], [process.argv[3]], { stdio: ["pipe", "ignore", "ignore"] });
console.log(p.pid);
setInterval(() => {}, 1000);
