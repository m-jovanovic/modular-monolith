import assert from "node:assert/strict";
import { EventEmitter } from "node:events";
import fs from "node:fs";
import https from "node:https";
import os from "node:os";
import path from "node:path";
import { after, afterEach, describe, it, mock } from "node:test";
import { copyCleanDirectory, extractTarGzBuffer, fetchBuffer } from "../src/tarball.mjs";
import { buildTarGz, mockGet } from "./helpers.mjs";

const TMP_ROOT = fs.mkdtempSync(path.join(os.tmpdir(), "cmm-tarball-test-"));

after(() => fs.rmSync(TMP_ROOT, { recursive: true, force: true }));

function makePaxRecord(key, value) {
  const body = `${key}=${value}\n`;
  let len = Buffer.byteLength(body) + 2;
  while (true) {
    const candidate = `${len} ${body}`;
    if (Buffer.byteLength(candidate) === len) {
      return candidate;
    }
    len = Buffer.byteLength(candidate);
  }
}

describe("tarball module", () => {
  describe("fetchBuffer", () => {
    afterEach(() => mock.restoreAll());
    const url = "https://example.com/archive.tar.gz";

    it("downloads and concatenates response chunks on HTTP 200", async () => {
      const seen = mockGet(() => ({ chunks: ["hello ", "modular_monolith"] }));
      assert.equal((await fetchBuffer(url)).toString("utf8"), "hello modular_monolith");
      assert.ok(seen.options.headers["User-Agent"].startsWith("create-modular-monolith/"));
    });

    it("rejects an archive that grows over the size cap", async () => {
      mockGet(() => ({ chunks: [Buffer.alloc(8), Buffer.alloc(8)] }));
      await assert.rejects(fetchBuffer(url, 5, { maxBytes: 10 }), /exceeded the 10-byte limit/);
    });

    it("stops before the body when the declared size is over the cap", async () => {
      const seen = mockGet(() => ({ headers: { "content-length": "11" } }));
      await assert.rejects(fetchBuffer(url, 5, { maxBytes: 10 }), /Template archive is 11 bytes, over the 10-byte limit/);
      assert.equal(seen.destroyed, 1);
    });

    it("rejects requests that time out", async () => {
      mock.method(https, "get", (_url, options) => {
        const req = new EventEmitter();
        req.destroy = (err) => queueMicrotask(() => req.emit("error", err));
        queueMicrotask(() => req.emit("timeout"));
        assert.equal(options.timeout, 25);
        return req;
      });
      await assert.rejects(fetchBuffer(url, 5, { timeoutMs: 25 }), /Timed out after 25 ms/);
    });

    it("follows HTTP 3xx redirects up to maxRedirects and rejects when exceeded", async () => {
      const seen = mockGet((target) =>
        target.endsWith("/start") ? { status: 302, headers: { location: "/final.tar.gz" } } : { chunks: ["redirected-ok"] });
      assert.equal((await fetchBuffer("https://example.com/start", 2)).toString("utf8"), "redirected-ok");
      assert.deepEqual(seen.urls, ["https://example.com/start", "https://example.com/final.tar.gz"]);
      await assert.rejects(fetchBuffer("https://example.com/start", 0), /Too many HTTP redirects/);
    });

    it("rejects on non-2xx status codes, response errors, and request errors", async () => {
      mockGet(() => ({ status: 404 }));
      await assert.rejects(fetchBuffer(url), /Failed to download template archive \(404\)/);
      mock.restoreAll();

      mockGet(() => ({ status: null }));
      await assert.rejects(fetchBuffer(url), /Failed to download template archive \(0\)/);
      mock.restoreAll();

      mockGet(() => ({ error: new Error("stream reset") }));
      await assert.rejects(fetchBuffer(url), /stream reset/);
      mock.restoreAll();

      mock.method(https, "get", () => {
        const req = new EventEmitter();
        queueMicrotask(() => req.emit("error", new Error("ECONNREFUSED")));
        return req;
      });
      await assert.rejects(fetchBuffer(url), /ECONNREFUSED/);
    });
  });

  describe("extractTarGzBuffer", () => {
    it("extracts regular files, directories, USTAR prefix, PAX headers, and ignores global PAX", () => {
      const dest = path.join(TMP_ROOT, "extracted-ok");
      const paxPayload =
        makePaxRecord("path", "repo-main/pax-dir/very-long-pax-file.txt") +
        makePaxRecord("comment", "ignored-meta") +
        "12 noequals\n" +
        "0 badlen\n";
      const paxNoSpace = "nospace";

      const gz = buildTarGz([
        // Root dir skipped by stripComponents=1
        { name: "repo-main/", typeFlag: "5" },
        // Global PAX header ('g') ignored
        { name: "pax_global_header", typeFlag: "g", content: "20 comment=global\n" },
        // Directory entry ('5')
        { name: "repo-main/empty-dir/", typeFlag: "5" },
        // Regular file with NUL typeFlag ('\0') and executable mode
        { name: "repo-main/scripts/run.sh", mode: "0000755", typeFlag: "\0", content: "#!/bin/sh\necho hi\n" },
        // Regular file using USTAR prefix (with trailing slash) and empty mode
        { name: "nested.txt", prefix: "repo-main/prefixed/", mode: "", typeFlag: "0", content: "from-prefix" },
        // PAX extended header ('x') overriding path
        { name: "PaxHeader", typeFlag: "x", content: paxPayload },
        { name: "placeholder", typeFlag: "0", content: "from-pax" },
        // PAX header with malformed record lacking space (falls back cleanly to entry name)
        { name: "PaxHeaderBad", typeFlag: "x", content: paxNoSpace },
        { name: "repo-main/./fallback\\win.txt", typeFlag: "0", content: "fallback-ok" },
        // Unsupported typeFlag (e.g. symlink '2') safely skipped
        { name: "repo-main/link", typeFlag: "2", content: "" },
      ]);

      extractTarGzBuffer(gz, dest, { stripComponents: 1 });

      assert.equal(fs.existsSync(path.join(dest, "empty-dir")), true);
      assert.equal(
        fs.readFileSync(path.join(dest, "scripts", "run.sh"), "utf8"),
        "#!/bin/sh\necho hi\n",
      );
      assert.equal(
        fs.readFileSync(path.join(dest, "prefixed", "nested.txt"), "utf8"),
        "from-prefix",
      );
      assert.equal(
        fs.readFileSync(path.join(dest, "pax-dir", "very-long-pax-file.txt"), "utf8"),
        "from-pax",
      );
      assert.equal(
        fs.readFileSync(path.join(dest, "fallback", "win.txt"), "utf8"),
        "fallback-ok",
      );
      assert.equal(fs.existsSync(path.join(dest, "link")), false);
    });

    it("reads PAX record lengths as bytes", () => {
      const dest = path.join(TMP_ROOT, "extracted-pax-bytes");
      const content = makePaxRecord("comment", "é") + makePaxRecord("path", "repo-main/ééééé.txt") + makePaxRecord("mtime", "1");
      extractTarGzBuffer(buildTarGz([{ name: "PaxHeader", typeFlag: "x", content }, { name: "short", content: "ok" }]), dest);
      assert.deepEqual(fs.readdirSync(dest), ["ééééé.txt"]);
    });

    it("refuses archive entries containing path traversal segments", () => {
      const dest = path.join(TMP_ROOT, "extracted-unsafe");
      const gz = buildTarGz([
        { name: "repo-main/../../escape.txt", typeFlag: "0", content: "evil" },
      ]);
      assert.throws(
        () => extractTarGzBuffer(gz, dest, { stripComponents: 1 }),
        /Refusing unsafe archive path/,
      );
    });

    it("works with default options (stripComponents = 1)", () => {
      const dest = path.join(TMP_ROOT, "extracted-default");
      const gz = buildTarGz([
        { name: "top/hello.txt", typeFlag: "0", content: "world" },
      ]);
      extractTarGzBuffer(gz, dest);
      assert.equal(fs.readFileSync(path.join(dest, "hello.txt"), "utf8"), "world");
    });
  });

  describe("copyCleanDirectory", () => {
    it("returns cleanly when source directory does not exist", () => {
      const missingSrc = path.join(TMP_ROOT, "does-not-exist");
      const dst = path.join(TMP_ROOT, "dst-missing");
      copyCleanDirectory(missingSrc, dst);
      assert.equal(fs.existsSync(dst), false);
    });

    it("copies nested files while skipping default build dirs", () => {
      const src = path.join(TMP_ROOT, "copy-src");
      const dst = path.join(TMP_ROOT, "copy-dst");
      fs.mkdirSync(path.join(src, "keep", "nested"), { recursive: true });
      fs.mkdirSync(path.join(src, "node_modules", "pkg"), { recursive: true });
      fs.mkdirSync(path.join(src, ".git"), { recursive: true });

      fs.writeFileSync(path.join(src, "root.txt"), "root", "utf8");
      fs.writeFileSync(path.join(src, "keep", "nested", "a.txt"), "nested", "utf8");
      fs.writeFileSync(path.join(src, "node_modules", "pkg", "index.js"), "skip", "utf8");
      fs.writeFileSync(path.join(src, ".git", "HEAD"), "skip", "utf8");

      copyCleanDirectory(src, dst);

      assert.equal(fs.readFileSync(path.join(dst, "root.txt"), "utf8"), "root");
      assert.equal(fs.readFileSync(path.join(dst, "keep", "nested", "a.txt"), "utf8"), "nested");
      assert.equal(fs.existsSync(path.join(dst, "node_modules")), false);
      assert.equal(fs.existsSync(path.join(dst, ".git")), false);
    });
  });
});
