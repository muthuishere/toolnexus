package main

// The panel on screen: what the judge was shown, what it picked, and what that
// cost. Rendered into the game page so one frame carries the decision and the
// consequence at once.

import (
	"encoding/json"
	"fmt"
	"sort"
)

const hudSource = `(() => {
  if (window.__hud) return "ok";
  const d = document.createElement('div'); d.id = '__hud';
  document.body.appendChild(d);
  const css = document.createElement('style');
  css.textContent = ` + "`" + `
    #__hud{position:fixed;right:0;top:0;width:430px;height:100vh;z-index:2147483646;
      background:#0d1117;color:#c9d1d9;border-left:1px solid #30363d;overflow:hidden;
      font:12px/1.5 ui-monospace,SFMono-Regular,Menlo,monospace}
    #__hud .hd{padding:10px 12px;border-bottom:1px solid #30363d;color:#3fb950;
      letter-spacing:.12em;text-transform:uppercase;font-size:10px;display:flex;justify-content:space-between}
    #__hud .sec{padding:9px 12px;border-bottom:1px solid #21262d}
    #__hud .lbl{color:#8b949e;font-size:9.5px;letter-spacing:.14em;text-transform:uppercase;margin-bottom:5px}
    #__hud .opt{margin-bottom:7px}
    #__hud .optn{display:flex;justify-content:space-between;color:#e6edf3;font-weight:700}
    #__hud .bar{height:3px;background:#21262d;margin:3px 0}
    #__hud .bar i{display:block;height:3px;background:#3fb950}
    #__hud .sent{color:#8b949e;font-size:11px}
    #__hud .feed div{margin-bottom:3px}
    #__hud .ok{color:#3fb950}#__hud .warn{color:#d29922}
    #__hud .ft{position:absolute;bottom:0;left:0;right:0;padding:8px 12px;
      border-top:1px solid #30363d;color:#6e7681;font-size:10px}
  ` + "`" + `;
  document.head.appendChild(css);
  d.innerHTML = '<div class=hd><span>TOOLNEXUS · GO</span><span id=hs></span></div>' +
    '<div class=sec><div class=lbl>state — what the judge is shown</div><div id=hstate class=sent></div></div>' +
    '<div class=sec><div class=lbl>the deck — gemini wrote these sentences</div><div id=hdeck></div></div>' +
    '<div class=sec><div class=lbl>decisions</div><div id=hfeed class=feed></div></div>' +
    '<div class=ft id=hft></div>';
  window.__hud = {
    begin(st, crit, ms){ document.getElementById('hstate').textContent = st;
      document.getElementById('hs').textContent = Math.round(ms) + ' ms to commit';
      document.getElementById('hdeck').innerHTML = Object.entries(crit).map(([k,v]) =>
        '<div class=opt><div class=optn><span>'+k+'</span><span id=p_'+k+'></span></div>' +
        '<div class=bar><i id=b_'+k+' style=width:0></i></div>' +
        '<div class=sent>'+v+'</div></div>').join(''); },
    answer(a){ for (const [k,p] of Object.entries(a.probs||{})) {
        const pe=document.getElementById('p_'+k), be=document.getElementById('b_'+k);
        if(pe) pe.textContent = p.toFixed(2); if(be) be.style.width = Math.round(p*100)+'%'; }
      const f=document.getElementById('hfeed');
      const cls = a.failedOpen ? 'warn' : 'ok';
      f.insertAdjacentHTML('afterbegin','<div><span class="'+cls+'">'+
        (a.failedOpen?'FAILED OPEN':'APPLIED')+'</span> '+a.plan+' · '+Math.round(a.latencyMs)+' ms'+
        (a.confidence?(' · conf '+a.confidence.toFixed(2)):'')+'</div>');
      while(f.children.length>14) f.lastChild.remove(); },
    foot(t){ document.getElementById('hft').textContent = t; },
  };
  return "ok";
})()`

func hudBegin(state string, criteria map[string]string, ms float64) string {
	keys := make([]string, 0, len(criteria))
	for k := range criteria {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	ord := make(map[string]string, len(criteria))
	for _, k := range keys {
		ord[k] = criteria[k]
	}
	c, _ := json.Marshal(ord)
	s, _ := json.Marshal(state)
	return fmt.Sprintf(`window.__hud.begin(%s, %s, %f)`, s, c, ms)
}

func hudAnswer(v Verdict) string {
	b, _ := json.Marshal(map[string]any{
		"plan": v.Plan, "probs": v.Probs, "confidence": v.Confidence,
		"latencyMs": v.LatencyMs, "failedOpen": v.FailedOpen != "",
	})
	return fmt.Sprintf(`window.__hud.answer(%s)`, b)
}
