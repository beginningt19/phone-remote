// Probes how the PeerJS meeting server forwards messages. Prints everything it sees.
const host = process.env.SERVER || "0.peerjs.com";
const rnd = () => Math.random().toString(36).slice(2, 10);
const note = (m) => console.log(`::notice::${m}`);
const wait = (ms) => new Promise((r) => setTimeout(r, ms));

function open(id, label) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(`wss://${host}/peerjs?key=peerjs&id=${id}&token=${rnd()}&version=1.5.4`);
    const timer = setTimeout(() => reject(new Error(`no OPEN for ${id}`)), 15000);
    ws.inbox = [];
    ws.onmessage = (e) => {
      const m = JSON.parse(e.data);
      console.log(`${label} got: ${String(e.data).slice(0, 200)}`);
      if (m.type === "OPEN") { clearTimeout(timer); resolve(ws); }
      else ws.inbox.push(m);
    };
    ws.onerror = (e) => reject(new Error(`socket error ${id}`));
    ws.onclose = (e) => console.log(`${label} closed ${e.code} ${e.reason}`);
  });
}

async function trial(n, idA, idB, payloadKind) {
  const a = await open(idA, `A${n}`);
  const b = await open(idB, `B${n}`);
  const hb = setInterval(() => { a.send('{"type":"HEARTBEAT"}'); b.send('{"type":"HEARTBEAT"}'); }, 5000);
  await wait(1000);
  const payload = payloadKind === "peerjs"
    ? { type: "data", connectionId: "dc_" + rnd(), label: "x", serialization: "json", reliable: true, sdp: { type: "offer", sdp: "v=0" } }
    : { k: "hello", pin: "1234" };
  b.send(JSON.stringify({ type: "OFFER", dst: idA, payload }));
  await wait(4000);
  a.send(JSON.stringify({ type: "ANSWER", dst: idB, payload: payloadKind === "peerjs" ? { type: "data", connectionId: payload.connectionId, sdp: { type: "answer", sdp: "v=0" } } : { k: "offer", sdp: "v=0" } }));
  await wait(4000);
  note(`trial ${n} [${payloadKind}] ids ${idA.length}ch: A received [${a.inbox.map((m) => m.type).join(",")}], B received [${b.inbox.map((m) => m.type).join(",")}]`);
  clearInterval(hb);
  a.close(); b.close();
  await wait(500);
}

try {
  await trial(1, "phoneremote-" + Math.floor(1e8 + Math.random() * 9e8), "phoneremote-v" + Math.floor(1e11 * Math.random()), "ours");
  await trial(2, "phoneremote-" + Math.floor(1e8 + Math.random() * 9e8), "phoneremote-v" + Math.floor(1e11 * Math.random()), "peerjs");
  await trial(3, crypto.randomUUID(), crypto.randomUUID(), "peerjs");
  await trial(4, crypto.randomUUID(), crypto.randomUUID(), "ours");
} catch (e) {
  console.log(`::error::${e}`);
}
