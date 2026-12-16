// One user's Hinge desktop. No URL, TCP destination or session name is supplied by a client.
import { DurableObject } from "cloudflare:workers";

const reject = status => new Response(null, { status, headers: { "Cache-Control": "no-store" } });
const encode = new TextEncoder();
const open = socket => socket.readyState === 1;
function close(socket) {
  try { socket.close(1000, "Desktop disconnected"); } catch { /* disconnected */ }
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.protocol !== "https:" || url.search || request.method !== "GET" ||
        request.headers.has("Origin") || request.headers.get("Upgrade")?.toLowerCase() !== "websocket")
      return reject(404);
    const role = url.pathname === "/v1/host" ? "host" : url.pathname === "/v1/phone" ? "phone" : null;
    if (!role) return reject(404);
    const key = role === "host" ? env.HOST_KEY : env.PHONE_KEY;
    const auth = request.headers.get("Authorization") || "";
    if (!/^[a-f0-9]{64}$/.test(key) || !/^Bearer [a-f0-9]{64}$/.test(auth) ||
        !crypto.subtle.timingSafeEqual(encode.encode(auth.slice(7)), encode.encode(key)))
      return reject(401);

    // Drop all credentials and client headers before entering the Durable Object.
    return env.DESKTOP.get(env.DESKTOP.idFromName("desktop")).fetch(
      "https://desktop.invalid/" + role, {headers: {Upgrade: "websocket"}});
  }
};

export class HingeDesktop extends DurableObject {
  fetch(request) {
    const isHost = new URL(request.url).pathname === "/host";
    const host = this.ctx.getWebSockets("host").find(open);
    if (isHost && host) return reject(409);
    if (!isHost && !host) return reject(503);
    if (!isHost && (host.deserializeAttachment().paired || this.ctx.getWebSockets("phone").some(open)))
      return reject(409);

    const [client, server] = Object.values(new WebSocketPair());
    server.binaryType = "arraybuffer";
    const role = isHost ? "host" : "phone";
    const id = isHost ? crypto.randomUUID() : host.deserializeAttachment().id;
    this.ctx.acceptWebSocket(server, [role]);
    server.serializeAttachment({role, id, paired: !isHost});
    if (!isHost) {
      host.serializeAttachment({role: "host", id, paired: true});
      try {
        host.send("ready");
        server.send("ready");
      } catch {
        close(server);
        close(host);
        return reject(503);
      }
    }
    return new Response(null, {status: 101, webSocket: client});
  }

  peer(socket) {
    const {role, id} = socket.deserializeAttachment();
    // Delayed close/error events from a previous desktop must never affect a new connection.
    return this.ctx.getWebSockets(role === "host" ? "phone" : "host")
      .find(other => open(other) && other.deserializeAttachment().id === id);
  }

  webSocketMessage(socket, message) {
    const other = this.peer(socket);
    const data = message instanceof ArrayBuffer && message.byteLength > 0 && message.byteLength <= 65536;
    const ack = typeof message === "string" && socket.deserializeAttachment().role === "phone" &&
      /^ack:[1-9][0-9]{0,17}$/.test(message);
    if (other && (data || ack)) {
      try { other.send(message); return; } catch { /* disconnect both peers */ }
    }
    this.webSocketClose(socket);
  }

  webSocketClose(socket) {
    const other = this.peer(socket);
    if (other) close(other);
    close(socket);
  }

  webSocketError(socket) { this.webSocketClose(socket); }
}
