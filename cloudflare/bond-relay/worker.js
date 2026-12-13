/**
 * WG Auto — مُرحّل الدمج المُشفَّر (SmartBond Relay)
 * --------------------------------------------------
 * يقبل قنوات WebSocket من تطبيق WG Auto (بمفتاح BOND_TOKEN) ويفتح لكل تدفّق
 * اتصال TCP حقيقي إلى وجهته، ثم يعيد البثّ في الاتجاهين.
 *
 * بروتوكول الإطار (WS binary): [id:u16 BE][flags:u8][payload…]
 *   SYN=0x01  فتح تدفّق (payload = "host:port" من العميل)
 *   ACK=0x02  تأكيد الفتح (SYN|ACK من المُرحّل)
 *   DATA=0x04 بيانات
 *   FIN=0x08  نصف إغلاق (أنهيت الكتابة)
 *   RST=0x10  إلغاء
 *
 * النشر: انظر README-AR.md (لوحة Cloudflare أو wrangler).
 * أضف سرّ BOND_TOKEN من إعدادات العامل قبل التشغيل.
 */
import { connect } from "cloudflare:sockets";

const FLAG_SYN = 0x01;
const FLAG_ACK = 0x02;
const FLAG_DATA = 0x04;
const FLAG_FIN = 0x08;
const FLAG_RST = 0x10;

const MAX_STREAMS = 128;                 // أقصى تدفّقات متزامنة لكل قناة
const MAX_QUEUED_PER_STREAM = 4 * 1024 * 1024; // حد تراكم الكتابة لكل تدفّق قبل إلغائه

const enc = new TextEncoder();

function frame(id, flags, payload) {
  const p = payload || new Uint8Array(0);
  const out = new Uint8Array(3 + p.length);
  out[0] = (id >> 8) & 0xff;
  out[1] = id & 0xff;
  out[2] = flags;
  out.set(p, 3);
  return out;
}

function parseTarget(s) {
  const i = s.lastIndexOf(":");
  if (i < 1) return null;
  const hostname = s.slice(0, i);
  const port = parseInt(s.slice(i + 1), 10);
  if (!hostname || !(port >= 1 && port <= 65535)) return null;
  return { hostname, port };
}

function serveChannel(ws) {
  /** @type {Map<number, {sock:any, writer:any, clientFin:boolean, queued:number}>} */
  const streams = new Map();
  let closed = false;

  const send = (id, flags, payload) => {
    if (closed) return;
    try {
      ws.send(frame(id, flags, payload));
    } catch (_e) {
      /* قناة ميتة — تُعالج عبر onclose */
    }
  };

  const drop = (id, why, expected) => {
    const st = streams.get(id);
    if (!st || (expected && st !== expected)) return;
    streams.delete(id);
    try { Promise.resolve(st.writer.abort()).catch(() => {}); } catch (_e) {}
    try { Promise.resolve(st.sock.close()).catch(() => {}); } catch (_e) {}
    send(id, FLAG_RST, enc.encode(String(why || "reset").slice(0, 120)));
  };

  // الوجهة ← العميل: ينتهي بإرسال FIN
  const pumpRemote = async (id, st) => {
    if (streams.get(id) !== st) return;
    try {
      const reader = st.sock.readable.getReader();
      while (true) {
        const { value, done } = await reader.read();
        if (done) break;
        if (streams.get(id) !== st || closed) return;
        if (value && value.byteLength) {
          send(id, FLAG_DATA, value);
        }
      }
      if (streams.get(id) === st) send(id, FLAG_FIN);
    } catch (e) {
      drop(id, e && e.message ? e.message : "read", st);
    } finally {
      if (streams.get(id) === st) streams.delete(id);
      try { Promise.resolve(st.writer.close()).catch(() => {}); } catch (_e) {}
      try { Promise.resolve(st.sock.close()).catch(() => {}); } catch (_e) {}
    }
  };

  ws.addEventListener("message", async (evt) => {
    if (typeof evt.data === "string") {
      // نصوص تحكّم بسيطة: نبضة "p" ← "p"
      if (evt.data === "p") {
        try { ws.send("p"); } catch (_e) {}
      }
      return;
    }
    let buf;
    try {
      buf = new Uint8Array(evt.data);
    } catch (_e) {
      return;
    }
    if (buf.length < 3) return;
    const id = (buf[0] << 8) | buf[1];
    const flags = buf[2];
    const payload = buf.subarray(3);

    try {
      if (flags & FLAG_SYN) {
        if (streams.has(id)) { send(id, FLAG_RST, enc.encode("dup")); return; }
        if (streams.size >= MAX_STREAMS) { send(id, FLAG_RST, enc.encode("full")); return; }
        const target = parseTarget(new TextDecoder().decode(payload));
        if (!target) { send(id, FLAG_RST, enc.encode("bad-target")); return; }
        let sock;
        let writer;
        try {
          sock = connect(target);
          writer = sock.writable.getWriter();
        } catch (_e) {
          if (sock) { try { Promise.resolve(sock.close()).catch(() => {}); } catch (_e2) {} }
          send(id, FLAG_RST, enc.encode("connect"));
          return;
        }
        const st = { sock, writer, clientFin: false, queued: 0 };
        streams.set(id, st);
        // ACK means the TCP socket is actually connected, not merely scheduled.
        // Pending opens count toward MAX_STREAMS and may be reset/closed meanwhile.
        try {
          await sock.opened;
        } catch (_e) {
          drop(id, "connect", st);
          return;
        }
        if (closed || streams.get(id) !== st) {
          try { await sock.close(); } catch (_e) {}
          return;
        }
        send(id, FLAG_SYN | FLAG_ACK);
        pumpRemote(id, st);
        return;
      }

      const st = streams.get(id);
      if (!st) { send(id, FLAG_RST, enc.encode("no-stream")); return; }

      if (flags & FLAG_DATA && payload.length) {
        st.queued += payload.length;
        // لا ننتظر (يُبطئ حدثاً واحداً فقط)، لكن نراقب التراكم ونلغي عند الحد
        st.writer.write(payload)
          .then(() => { st.queued -= payload.length; })
          .catch(() => drop(id, "write", st));
        if (st.queued > MAX_QUEUED_PER_STREAM) {
          drop(id, "slow-destination", st);
          return;
        }
      }
      if (flags & FLAG_FIN && !st.clientFin) {
        st.clientFin = true;
        try { await st.writer.close(); } catch (_e) { drop(id, "write-close", st); return; }
      }
      if (flags & FLAG_RST) {
        streams.delete(id);
        try { Promise.resolve(st.writer.abort()).catch(() => {}); } catch (_e) {}
        try { Promise.resolve(st.sock.close()).catch(() => {}); } catch (_e) {}
      }
    } catch (e) {
      drop(id, e && e.message ? e.message : "err");
    }
  });

  ws.addEventListener("close", () => {
    closed = true;
    for (const [id, st] of streams) {
      try { Promise.resolve(st.writer.abort()).catch(() => {}); } catch (_e) {}
      try { Promise.resolve(st.sock.close()).catch(() => {}); } catch (_e) {}
      streams.delete(id);
    }
  });
  ws.addEventListener("error", () => { /* يُعالَج عبر close */ });
}

export default {
  async fetch(req, env) {
    const url = new URL(req.url);

    // فحص صحة العامل — افتحه من المتصفح بعد النشر:
    // https://<اسم-العامل>.<اسمك>.workers.dev/health
    if (url.pathname === "/health") {
      return Response.json({
        ok: true,
        svc: "wgauto-bond-relay",
        tokenSet: !!(env.BOND_TOKEN || ""),
        ws: "/m"
      });
    }

    // صفحة تعريف بسيطة على الجذر (بدل 404) تسهّل التحقق من نجاح النشر.
    if (url.pathname === "/" || url.pathname === "") {
      return Response.json({
        svc: "wgauto-bond-relay",
        ok: true,
        usage: {
          health: "/health",
          channel: "/m (WebSocket + X-Bond-Token أو ?t=الرمز)"
        },
        tokenSet: !!(env.BOND_TOKEN || "")
      });
    }

    if (url.pathname === "/m") {
      const token = env.BOND_TOKEN || "";
      if (!token) {
        return Response.json(
          { error: "BOND_TOKEN غير مضبوط — أضفه سرّاً (Secret) من إعدادات العامل" },
          { status: 500 }
        );
      }
      // الترويسة أولاً (هذا ما يرسله التطبيق)، ثم ?t= كبديل للاختبار من المتصفح.
      const given = req.headers.get("X-Bond-Token") || url.searchParams.get("t") || "";
      if (given !== token) {
        return Response.json({ error: "رمز وصول غير صحيح" }, { status: 403 });
      }
      if ((req.headers.get("Upgrade") || "").toLowerCase() !== "websocket") {
        return Response.json({ error: "هذه نقطة قناة WebSocket فقط (اتجاه التطبيق)" }, { status: 426 });
      }
      const pair = new WebSocketPair();
      const [client, server] = Object.values(pair);
      server.accept();
      serveChannel(server);
      return new Response(null, { status: 101, webSocket: client });
    }

    return Response.json({ error: "Not found" }, { status: 404 });
  }
};
