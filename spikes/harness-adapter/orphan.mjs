import {spawn} from "node:child_process";
const p = spawn(process.argv[2], [new URL("./driver.mjs", import.meta.url).pathname], {stdio:["pipe","ignore","ignore"]});
console.log(p.pid); setInterval(()=>{}, 1000);
