// Checks that the PeerJS meeting server forwards our message types and sizes
// both ways. Run on GitHub Actions (needs Node 22 for the built-in WebSocket).
const host = process.env.SERVER || "0.peerjs.com";
const rnd = () => Math.random().toString(36).slice(2, 12);
const idA = "phoneremote-test-a" + rnd();
const idB = "phoneremote-test-b" + rnd();
const note = (m) => console.log(`::notice::${m}`);
const err = (m) => console.log(`::error::${m}`);

function open(id) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(`wss://${host}/peerjs?key=peerjs&id=${id}&token=${rnd()}&version=1.5.4`);
    const timer = setTimeout(() => reject(new Error(`no OPEN for ${id}`)), 15000);
    ws.inbox = [];
    ws.onmessage = (e) => {
      const m = JSON.parse(e.data);
      if (m.type === "OPEN") { clearTimeout(timer); resolve(ws); }
      else ws.inbox.push(m);
    };
    ws.onerror = (e) => reject(new Error(`socket error ${id}: ${e.message || e}`));
  });
}

const wait = (ms) => new Promise((r) => setTimeout(r, ms));
async function waitFor(ws, pred, ms = 10000) {
  const end = Date.now() + ms;
  while (Date.now() < end) {
    const i = ws.inbox.findIndex(pred);
    if (i >= 0) return ws.inbox.splice(i, 1)[0];
    await wait(100);
  }
  return null;
}

let ok = true;
try {
  const a = await open(idA);
  const b = await open(idB);
  note(`both connected to ${host}`);
  const bigSdp = "v=0\r\n" + "a=x:".padEnd(6000, "y");
  b.send(JSON.stringify({ type: "OFFER", dst: idA, payload: { k: "hello", pin: "1234" } }));
  const hello = await waitFor(a, (m) => m.type === "OFFER" && m.payload?.k === "hello");
  if (hello) note(`hello forwarded, src=${hello.src === idB}`); else { ok = false; err("hello NOT forwarded"); }
  a.send(JSON.stringify({ type: "OFFER", dst: idB, payload: { k: "offer", sdp: bigSdp, ice: [] } }));
  const offer = await waitFor(b, (m) => m.type === "OFFER" && m.payload?.k === "offer");
  if (offer) note(`6KB offer forwarded, intact=${offer.payload.sdp === bigSdp}`); else { ok = false; err("offer NOT forwarded"); }
  b.send(JSON.stringify({ type: "ANSWER", dst: idA, payload: { k: "answer", sdp: bigSdp } }));
  const ans = await waitFor(a, (m) => m.type === "ANSWER");
  if (ans) note("answer forwarded"); else { ok = false; err("answer NOT forwarded"); }
  for (let i = 0; i < 6; i++) a.send(JSON.stringify({ type: "CANDIDATE", dst: idB, payload: { k: "cand", c: { sdpMid: "0", sdpMLineIndex: 0, candidate: `candidate:${i} 1 udp 1 192.168.1.${i} 5000 typ host` } } }));
  await wait(1500);
  const cands = b.inbox.filter((m) => m.type === "CANDIDATE").length;
  if (cands === 6) note("6/6 candidates forwarded"); else { ok = false; err(`only ${cands}/6 candidates forwarded`); }
  b.send(JSON.stringify({ type: "OFFER", dst: "phoneremote-nobody-" + rnd(), payload: { k: "hello" } }));
  const exp = await waitFor(b, (m) => m.type === "EXPIRE", 20000);
  note(exp ? "EXPIRE received for offline peer" : "no EXPIRE for offline peer within 20s");
  a.close(); b.close();
} catch (e) {
  ok = false;
  err(String(e));
}
process.exit(ok ? 0 : 1);
