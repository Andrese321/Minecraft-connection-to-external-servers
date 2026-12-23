// Puente HTTPS para consolas con Minecraft 26.70 o posterior.
//
// Esas consolas solo entran por dirección a servidores que contestan por HTTPS con un certificado de
// confianza. Muchos servidores solo hablan HTTP. Este programa, alojado en Cloudflare Workers (que ya
// pone el certificado), pasa al servidor las dos peticiones con las que empieza la conexión:
//
//   GET  /v1/join        ¿hablas NetherNet?
//   POST /v1/join/<id>   intercambio de la oferta y la respuesta WebRTC (SDP)
//
// La partida NO pasa por aquí: va directa entre la consola y el servidor. Solo se reenvía al servidor
// de la variable TARGET, para que nadie pueda usar el puente para llegar a otros sitios.

import { connect } from "cloudflare:sockets";

/** Servidor de Minecraft al que lleva el puente, si no se ha puesto la variable TARGET. */
const DEFAULT_TARGET = "172.96.172.240:25776";

const MAX_BODY = 1024 * 1024; // un SDP ocupa unos pocos KB
const TIMEOUT_MS = 20_000;

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const target = parseTarget(env.TARGET || DEFAULT_TARGET);
    if (!target) return text(500, "La variable TARGET no es válida (ejemplo: 203.0.113.5:19132)");

    const isProbe = request.method === "GET" && url.pathname === "/v1/join";
    const isOffer = request.method === "POST" && /^\/v1\/join\/\d{1,20}$/.test(url.pathname);
    if (request.method === "GET" && url.pathname === "/") return home(target);
    if (!isProbe && !isOffer) return text(404, "No encontrado");

    let body = new Uint8Array();
    if (isOffer) {
      if (Number(request.headers.get("content-length") ?? 0) > MAX_BODY) return text(413, "Demasiado grande");
      body = new Uint8Array(await request.arrayBuffer());
      if (body.length > MAX_BODY) return text(413, "Demasiado grande");
    }
    try {
      const answer = await forward(target, request.method, url.pathname + url.search, body);
      const headers = { "cache-control": "no-store" };
      if (answer.type) headers["content-type"] = answer.type;
      return new Response(answer.body.length ? answer.body : null, { status: answer.status, headers });
    } catch (error) {
      console.log(`fallo al hablar con ${target.host}:${target.port}: ${error}`);
      return text(502, "El servidor de Minecraft no contesta");
    }
  },
};

export function parseTarget(value) {
  const m = /^\s*([A-Za-z0-9.-]+):(\d{1,5})\s*$/.exec(value ?? "");
  if (!m || Number(m[2]) < 1 || Number(m[2]) > 65535) return null;
  return { host: m[1], port: Number(m[2]) };
}

/**
 * Petición HTTP/1.1 sobre un socket TCP. No se usa fetch() porque Workers no deja pedir por él
 * direcciones IP sueltas, y los servidores de Minecraft suelen ser justo eso.
 */
async function forward(target, method, path, body) {
  const socket = connect({ hostname: target.host, port: target.port });
  let timer;
  const timeout = new Promise((_, reject) => {
    timer = setTimeout(() => reject(new Error("tiempo agotado")), TIMEOUT_MS);
  });
  try {
    return await Promise.race([exchange(socket, target, method, path, body), timeout]);
  } finally {
    clearTimeout(timer);
    socket.close().catch(() => {});
  }
}

async function exchange(socket, target, method, path, body) {
  const head = [
    `${method} ${path} HTTP/1.1`,
    `Host: ${target.host}:${target.port}`,
    "User-Agent: libhttpclient/1.0.0.0",
    "Accept: */*",
    "Connection: close",
  ];
  if (method === "POST") head.push("Content-Type: application/sdp", `Content-Length: ${body.length}`);
  const writer = socket.writable.getWriter();
  await writer.write(concat([new TextEncoder().encode(head.join("\r\n") + "\r\n\r\n"), body]));
  writer.releaseLock();
  return readResponse(socket.readable.getReader());
}

async function readResponse(reader) {
  let data = new Uint8Array();
  let headEnd = -1;
  const more = async () => {
    const { value, done } = await reader.read();
    if (done) return false;
    data = concat([data, value]);
    if (data.length > MAX_BODY + 65536) throw new Error("respuesta demasiado grande");
    return true;
  };
  while ((headEnd = indexOfHeadEnd(data)) < 0) if (!(await more())) throw new Error("respuesta incompleta");

  const [statusLine, ...lines] = new TextDecoder().decode(data.subarray(0, headEnd)).split("\r\n");
  const status = Number(/^HTTP\/1\.\d (\d{3})/.exec(statusLine)?.[1]);
  if (!(status >= 200 && status <= 599)) throw new Error(`respuesta no válida: ${statusLine.slice(0, 60)}`);
  const headers = new Map(lines.map((l) => [l.slice(0, l.indexOf(":")).toLowerCase(), l.slice(l.indexOf(":") + 1).trim()]));
  const start = headEnd + 4;
  const result = (body) => ({ status, type: headers.get("content-type"), body: status === 204 || status === 304 ? new Uint8Array() : body });

  if (/chunked/i.test(headers.get("transfer-encoding") ?? "")) {
    for (;;) {
      const decoded = decodeChunks(data.subarray(start));
      if (decoded) return result(decoded);
      if (!(await more())) throw new Error("respuesta incompleta");
    }
  }
  const length = headers.has("content-length") ? Number(headers.get("content-length")) : Infinity;
  while (data.length - start < length) {
    if (await more()) continue;
    if (length !== Infinity) throw new Error("respuesta incompleta");
    break;
  }
  return result(data.slice(start, length === Infinity ? undefined : start + length));
}

function indexOfHeadEnd(d) {
  for (let i = 0; i + 3 < d.length; i++) if (d[i] === 13 && d[i + 1] === 10 && d[i + 2] === 13 && d[i + 3] === 10) return i;
  return -1;
}

/** Junta los trozos de una respuesta "chunked", o null si todavía falta algo. */
export function decodeChunks(d) {
  const parts = [];
  let pos = 0;
  for (;;) {
    let eol = pos;
    while (eol + 1 < d.length && !(d[eol] === 13 && d[eol + 1] === 10)) eol++;
    if (eol + 1 >= d.length) return null;
    const size = parseInt(new TextDecoder().decode(d.subarray(pos, eol)), 16);
    if (!Number.isFinite(size)) throw new Error("trozo no válido");
    if (size === 0) return concat(parts);
    if (eol + 2 + size + 2 > d.length) return null;
    parts.push(d.subarray(eol + 2, eol + 2 + size));
    pos = eol + 2 + size + 2;
  }
}

function concat(parts) {
  const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
  let at = 0;
  for (const p of parts) {
    out.set(p, at);
    at += p.length;
  }
  return out;
}

const text = (status, message) =>
  new Response(message + "\n", { status, headers: { "content-type": "text/plain; charset=utf-8", "cache-control": "no-store" } });

/** Página para comprobar desde el navegador que el puente funciona. */
async function home(target) {
  let state;
  try {
    const answer = await forward(target, "GET", "/v1/join", new Uint8Array());
    if (answer.status !== 200) throw new Error(`HTTP ${answer.status}`);
    const s = JSON.parse(new TextDecoder().decode(answer.body) || "{}");
    state = `FUNCIONA. Servidor: ${s.name ?? "(sin nombre)"} · versión ${s.version ?? "?"} · ${s.players ?? 0}/${s.maxPlayers ?? 0} jugadores`;
  } catch {
    state = "El puente está encendido, pero el servidor de Minecraft no le contesta.";
  }
  return text(200, `Puente HTTPS para Minecraft → ${target.host}:${target.port}\n\n${state}\n\nCopia la dirección de esta página en la app, en «Puente HTTPS».`);
}
