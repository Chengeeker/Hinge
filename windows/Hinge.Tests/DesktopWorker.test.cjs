// Run with node --test and Miniflare available in node_modules or NODE_PATH.
const { test } = require("node:test");
const assert = require("node:assert/strict");
const { randomBytes } = require("node:crypto");
const { join } = require("node:path");
const { Miniflare, convertV4MiniflareOptions = options => options } = require("miniflare");

const hostKey = randomBytes(32).toString("hex");
const phoneKey = randomBytes(32).toString("hex");
function next(socket, type = "message") {
  const event = new Error("Timed out waiting for " + type);
  return new Promise((resolve, reject) => {
    const timeout = setTimeout(() => reject(event), 4000);
    socket.addEventListener(type, ev => { clearTimeout(timeout); resolve(ev.data); }, {once: true});
  });
}

test("dedicated desktop rendezvous, opaque records and teardown", {timeout: 30000}, async t => {
  const runtime = new Miniflare(convertV4MiniflareOptions({workers: [{
    name: "hinge-desktop",
    modules: true, compatibilityDate: "2026-09-01",
    scriptPath: join(__dirname, "../Hinge.Core/Hinge.Desktop.Worker.mjs"),
    durableObjects: {DESKTOP: {className:"HingeDesktop", useSQLite:true}},
    bindings: {HOST_KEY: hostKey, PHONE_KEY: phoneKey}
  }]}));
  t.after(() => runtime.dispose());
  const connect = (path, key, extra = {}) => runtime.dispatchFetch("https://desktop.example/v1/" + path,
    { headers: {Upgrade:"websocket", Authorization:"Bearer " + key, ...extra}});
  assert.equal((await connect("other", hostKey)).status, 404);
  assert.equal((await connect("host?url=foo", hostKey)).status, 404);
  assert.equal((await connect("host", phoneKey)).status, 401);
  assert.equal((await connect("phone", hostKey)).status, 401);
  assert.equal((await connect("host", hostKey, {Origin:"https://other.example"})).status, 404);
  assert.equal((await connect("phone", phoneKey)).status, 503);
  async function pair() {
    const first = await connect("host", hostKey);
    assert.equal(first.status, 101);
    const host = first.webSocket;
    host.accept();
    assert.equal((await connect("host", hostKey)).status, 409);
    const hostReady = next(host);
    const second = await connect("phone", phoneKey);
    assert.equal(second.status, 101);
    const phone = second.webSocket;
    const phoneReady = next(phone);
    phone.accept();
    assert.equal(await hostReady, "ready");
    assert.equal(await phoneReady, "ready");
    assert.equal((await connect("phone", phoneKey)).status, 409);
    return {host, phone};
  }
  const {host, phone} = await pair();
  for (const [from, to, size] of [[host, phone, 65536], [phone, host, 17], [host, phone, 65536]]) {
    const sent = randomBytes(size);
    const result = next(to);
    from.send(sent);
    assert.deepEqual(Buffer.from(await result), sent);
  }
  const ack = next(host);
  phone.send("ack:131072");
  assert.equal(await ack, "ack:131072");
  const disconnected = next(host, "close");
  phone.close(1000);
  await disconnected;
  host.close();
  for (const invalid of ["ready", randomBytes(65537)]) {
    const current = await pair();
    // As in the apps, the mobile TLS client sends the first record.
    const received = next(current.host);
    const initial = randomBytes(40);
    current.phone.send(initial);
    assert.deepEqual(Buffer.from(await received), initial);
    const closed = Promise.all([
      next(current.phone, "close"),
      next(current.host, "close")
    ]);
    current.host.send(invalid);
    await closed;
    current.host.close();
    current.phone.close();
  }
});
