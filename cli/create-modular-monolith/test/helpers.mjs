import { EventEmitter } from "node:events";
import https from "node:https";
import { mock } from "node:test";
import zlib from "node:zlib";

function createTarEntry({
  name = "",
  mode = "0000644",
  typeFlag = "0",
  prefix = "",
  content = Buffer.alloc(0),
}) {
  const payload = Buffer.isBuffer(content) ? content : Buffer.from(content, "utf8");
  const header = Buffer.alloc(512, 0);
  header.write(name, 0, Math.min(Buffer.byteLength(name), 100), "utf8");
  if (mode) {
    header.write(mode, 100, Math.min(mode.length, 8), "utf8");
  }
  const sizeOctal = payload.length > 0 ? payload.length.toString(8).padStart(11, "0") : "";
  if (sizeOctal) {
    header.write(sizeOctal, 124, 12, "utf8");
  }
  header[156] = typeFlag === "\0" ? 0 : typeFlag.charCodeAt(0);
  if (prefix) {
    header.write(prefix, 345, Math.min(Buffer.byteLength(prefix), 155), "utf8");
  }

  const paddedLen = Math.ceil(payload.length / 512) * 512;
  const paddedPayload = Buffer.alloc(paddedLen, 0);
  payload.copy(paddedPayload);
  return Buffer.concat([header, paddedPayload]);
}

export function buildTarGz(entries) {
  const eof = Buffer.alloc(1024, 0);
  const tar = Buffer.concat([...entries.map(createTarEntry), eof]);
  return zlib.gzipSync(tar);
}

/** Replaces https.get. `respond` maps a URL to { status, headers, chunks, error }; the returned object records the calls. */
export function mockGet(respond) {
  const seen = { urls: [], options: null, destroyed: 0 };
  mock.method(https, "get", (url, options, callback) => {
    seen.urls.push(url);
    seen.options = options;
    const { status = 200, headers = {}, chunks = [], error } = respond(url);
    const res = Object.assign(new EventEmitter(), {
      statusCode: status,
      headers,
      resume: () => {},
      destroy: () => (seen.destroyed += 1),
    });
    queueMicrotask(() => {
      callback(res);
      for (const chunk of chunks) res.emit("data", Buffer.from(chunk));
      if (error) res.emit("error", error);
      else res.emit("end");
    });
    return new EventEmitter();
  });
  return seen;
}
