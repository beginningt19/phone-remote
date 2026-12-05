// Checks ntfy.sh as the meeting point: subscribe over WebSocket, publish over HTTP,
// measure delivery time and what happens with bigger messages.
const server = process.env.SERVER || "ntfy.sh";
const note = (m) => console.log(`::notice::${m}`);
const wait = (ms) => new Promise((r) => setTimeout(r, ms));
const hex = (n) => [...crypto.getRandomValues(new Uint8Array(n))].map((b) => b.toString(16).padStart(2, "0")).join("");

function sub(topic) {
  return new Promise((resolve, reject) => {
    const since = Math.floor(Date.now() / 1000);
    const ws = new WebSocket(`wss://${server}/${topic}/ws?since=${since}`);
    ws.got = [];
    const t = setTimeout(() => reject(new Error("no open event")), 15000);
    ws.onmessage = (e) => {
      const m = JSON.parse(e.data);
      if (m.event === "open") { clearTimeout(t); resolve(ws); }
      else if (m.event === "message") ws.got.push({ at: Date.now(), m });
    };
    ws.onerror = () => reject(new Error("ws error"));
  });
}

async function pub(topic, body) {
  const t0 = Date.now();
  const r = await fetch(`https://${server}/${topic}`, { method: "POST", body, headers: { Firebase: "no" } });
  return { status: r.status, t0, text: (await r.text()).slice(0, 160) };
}

try {
  const topic = "phrm_" + hex(16);
  const ws = await sub(topic);
  note("subscribed OK");
  for (const size of [300, 2800, 3900, 6000]) {
    const body = JSON.stringify({ k: "test", size, pad: "x".repeat(size) });
    const p = await pub(topic, body);
    await wait(2500);
    const hit = ws.got.find((g) => g.m.message === body || (g.m.attachment && g.m.message.includes("attachment")) || g.m.attachment);
    if (hit) {
      note(`size ${body.length}: HTTP ${p.status}, delivered in ${hit.at - p.t0} ms, inline=${hit.m.message === body}, attachment=${!!hit.m.attachment}${hit.m.attachment ? " url=" + hit.m.attachment.url.slice(0, 40) : ""}`);
      ws.got = ws.got.filter((g) => g !== hit);
    } else {
      note(`size ${body.length}: HTTP ${p.status} NOT delivered (${p.text})`);
    }
  }
  // burst of 6 quick messages
  const t0 = Date.now();
  await Promise.all([...Array(6)].map((_, i) => pub(topic, JSON.stringify({ k: "burst", i }))));
  await wait(2500);
  note(`burst: ${ws.got.length}/6 delivered, first after ${ws.got.length ? ws.got[0].at - t0 : -1} ms`);
  ws.close();
} catch (e) {
  console.log(`::error::${e}`);
}
