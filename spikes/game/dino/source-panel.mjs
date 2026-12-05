// The left panel: the toolnexus program, on screen next to what it is doing.
// Injected into the game page so ONE Playwright frame carries both — no screen
// capture, no window placement, nothing to line up by hand.
import { readFileSync } from "node:fs"

const esc = (s) => s.replace(/[&<>]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;" })[c])

// Deliberately crude: comments, strings, keywords. A tokenizer would be a
// dependency, and this is a panel in a demo.
const hl = (line) => {
  const t = esc(line)
  if (/^\s*\/\//.test(t)) return `<i>${t}</i>`
  return t
    .replace(/(&quot;|")([^"]*)(")/g, '<s>"$2"</s>')
    .replace(/\b(import|from|const|await|async|function|return|new|try|catch|throw|export)\b/g, "<k>$1</k>")
    .replace(/\b(createClassifier|choice|noul|evaluate)\b/g, "<f>$1</f>")
}

export function sourcePanel(file, { title = "arms-toolnexus.mjs", from = 1, to = 9e9 } = {}) {
  const lines = readFileSync(file, "utf8").split("\n").slice(from - 1, to)
  const html = lines.map(hl).join("\n")
  return `(() => {
  const d = document.createElement('div'); d.id='__src';
  d.innerHTML = ${JSON.stringify(`<div class=hd>${title}</div><pre>${html}</pre>`)};
  const css = document.createElement('style');
  css.textContent = \`
    #__src{position:fixed;left:0;top:0;width:620px;height:100vh;z-index:2147483646;
      background:#0d1117;color:#c9d1d9;border-right:1px solid #30363d;overflow:hidden;
      font:11.5px/1.45 ui-monospace,SFMono-Regular,Menlo,monospace}
    #__src .hd{padding:8px 12px;border-bottom:1px solid #30363d;color:#3fb950;
      letter-spacing:.14em;text-transform:uppercase;font-size:10px}
    #__src pre{margin:0;padding:10px 12px;white-space:pre-wrap;word-break:break-word}
    #__src i{color:#6e7681;font-style:normal}
    #__src s{color:#a5d6ff;text-decoration:none}
    #__src k{color:#ff7b72}
    #__src f{color:#d2a8ff}
    body{margin-left:620px !important}
  \`;
  document.head.appendChild(css); document.body.appendChild(d);

  // The host page is a content site with merchandise blocks and a footer. Hide
  // everything that is not the game, then pin the canvas in the gap between the
  // source panel and the HUD so the frame is: code | game | reasoning.
  for (const el of Array.from(document.body.children)) {
    if (el.id !== '__src' && el.id !== '__hud') el.style.display = 'none';
  }
  const c = document.querySelector('.runner-canvas') || document.querySelector('canvas');
  if (c) {
    // Walk up un-hiding the canvas's ancestors, then hide their OTHER children —
    // otherwise the host page's 'press space to play' copy rides along with it.
    let n = c;
    while (n && n !== document.body) {
      n.style.display = '';
      const parent = n.parentElement;
      if (parent && parent !== document.body) {
        for (const sib of Array.from(parent.children)) if (sib !== n) sib.style.display = 'none';
      }
      n = parent;
    }
    c.style.cssText += ';position:fixed;left:640px;top:38%;width:520px;height:auto;' +
      'z-index:2147483645;image-rendering:pixelated;transform:scale(1.25);transform-origin:left top';
  }
  document.documentElement.style.overflow = 'hidden';
  document.body.style.background = '#f7f7f7';
})()`
}
