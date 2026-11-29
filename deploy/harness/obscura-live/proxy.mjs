#!/usr/bin/env node
// obscura-live: transparent MCP stdio proxy in front of `obscura mcp`.
//
// Obscura gives every CDP connection its own V8 isolates, so a second client can never watch the agent's
// pages. This proxy sits on the agent's own MCP connection instead: it forwards every JSON-RPC line
// unchanged and, after each page-changing tool call, asks Obscura for a screenshot on the same session and
// publishes it at http://127.0.0.1:3090/live (SSE + latest PNG). The agent sees exactly the original tools.
import { spawn } from "node:child_process";
import http from "node:http";
import readline from "node:readline";
import { readFileSync } from "node:fs";

const OBSCURA = process.env.OBSCURA_BIN || "/root/obscura/obscura";
const PORT = Number(process.env.OBSCURA_LIVE_PORT || 3090);
const VIEWER = readFileSync(new URL("./viewer.html", import.meta.url));
const OWN = "__obscura_live_";
const ACTIONS = new Set([
  "browser_navigate", "browser_click", "browser_fill", "browser_type", "browser_press_key", "browser_select_option",
  "browser_back", "browser_forward", "browser_reload", "browser_scroll", "browser_fill_form", "browser_evaluate",
  "browser_tab_new", "browser_tab_switch", "browser_tab_close", "browser_set_storage_state", "browser_wait_for",
  "browser_wait_for_text", "browser_wait_for_function",
]);

const child = spawn(OBSCURA, ["mcp", ...process.argv.slice(2)], { stdio: ["pipe", "pipe", "inherit"] });
child.on("exit", (code) => process.exit(code ?? 1));
process.stdin.on("end", () => child.stdin.end());

const calls = new Map(); // agent request id -> { name, args }
const own = new Map(); // proxy request id -> resolve
let ownSeq = 0;

// agent -> obscura: pass through, remembering which tool each request id calls
readline.createInterface({ input: process.stdin, crlfDelay: Infinity }).on("line", (line) => {
  try {
    const m = JSON.parse(line);
    if (m.method === "tools/call" && m.id !== undefined) calls.set(JSON.stringify(m.id), { name: m.params?.name, args: m.params?.arguments ?? {} });
  } catch { /* not JSON: forward as is */ }
  child.stdin.write(line + "\n");
});

// obscura -> agent: pass through, except replies to the proxy's own requests
readline.createInterface({ input: child.stdout, crlfDelay: Infinity }).on("line", (line) => {
  let m;
  try { m = JSON.parse(line); } catch { process.stdout.write(line + "\n"); return; }
  const key = m.id === undefined ? undefined : JSON.stringify(m.id);
  if (key !== undefined && own.has(key)) { own.get(key)(m); own.delete(key); return; }
  process.stdout.write(line + "\n");
  const call = key !== undefined ? calls.get(key) : undefined;
  if (!call) return;
  calls.delete(key);
  const failed = m.error || m.result?.isError;
  note(call, failed);
  if (call.name === "browser_screenshot" && !failed) publish(imageOf(m), call);
  else if (ACTIONS.has(call.name) && !failed) capture(call);
  else if (call.name === "browser_close") { frame = null; broadcast(); }
});

function request(name, args, timeoutMs = 20000) {
  const id = OWN + ++ownSeq;
  return new Promise((resolve) => {
    const timer = setTimeout(() => { own.delete(JSON.stringify(id)); resolve(null); }, timeoutMs);
    own.set(JSON.stringify(id), (m) => { clearTimeout(timer); resolve(m); });
    child.stdin.write(JSON.stringify({ jsonrpc: "2.0", id, method: "tools/call", params: { name, arguments: args } }) + "\n");
  });
}

const imageOf = (m) => (m?.result?.content ?? []).find((c) => c.type === "image") ?? null;
const textOf = (m) => (m?.result?.content ?? []).filter((c) => c.type === "text").map((c) => c.text).join("\n");

// One capture at a time; actions that land while one runs coalesce into a single follow-up.
let capturing = false, pendingCall = null;
async function capture(call) {
  if (capturing) { pendingCall = call; return; }
  capturing = true;
  try {
    const shot = await request("browser_screenshot", {});
    const where = await request("browser_evaluate", { expression: "JSON.stringify([location.href, document.title])" }, 5000);
    let url = "", title = "";
    try { [url, title] = JSON.parse(JSON.parse(textOf(where)) ?? "[]"); } catch {
      try { [url, title] = JSON.parse(textOf(where)); } catch { /* page without location */ }
    }
    publish(imageOf(shot), call, url, title);
  } finally {
    capturing = false;
    if (pendingCall) { const c = pendingCall; pendingCall = null; capture(c); }
  }
}

// ---------------- state + HTTP viewer ----------------
let frame = null; // { seq, png, mime, ts, tool, detail, url, title }
let seq = 0;
const log = [];
const clients = new Set();

function detail(call) {
  const a = call.args ?? {};
  const target = a.ref ?? a.selector ?? "";
  switch (call.name) {
    case "browser_navigate": case "browser_tab_new": return a.url ?? "";
    case "browser_fill": case "browser_type": return `${target} ← ${"•".repeat(Math.min(String(a.value ?? a.text ?? "").length, 12))}`;
    case "browser_fill_form": return `${(a.fields ?? []).length} campos`;
    case "browser_press_key": return a.key ?? "";
    case "browser_scroll": return a.direction ?? "down";
    case "browser_evaluate": return "script na página";
    default: return String(target);
  }
}

function note(call, failed) {
  if (!String(call.name).startsWith("browser_")) return;
  log.unshift({ ts: Date.now(), tool: call.name.replace("browser_", ""), detail: detail(call), failed: !!failed });
  log.length = Math.min(log.length, 40);
  broadcast();
}

function publish(img, call, url = frame?.url ?? "", title = frame?.title ?? "") {
  if (!img?.data) return;
  frame = { seq: ++seq, png: Buffer.from(img.data, "base64"), mime: img.mimeType || "image/png", ts: Date.now(), tool: call.name, detail: detail(call), url, title };
  broadcast();
}

const state = () => ({ frame: frame && { seq: frame.seq, ts: frame.ts, tool: frame.tool, detail: frame.detail, url: frame.url, title: frame.title }, log });

function broadcast() {
  const data = `data: ${JSON.stringify(state())}\n\n`;
  for (const res of clients) res.write(data);
}

const server = http.createServer((req, res) => {
  const full = new URL(req.url, "http://x").pathname;
  if (full === "/live") { res.writeHead(301, { Location: "/live/" }); return res.end(); } // relative URLs need the slash
  const path = full.replace(/^\/live/, "") || "/";
  const nocache = { "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff" };
  if (path === "/" ) { res.writeHead(200, { ...nocache, "Content-Type": "text/html; charset=utf-8" }); return res.end(VIEWER); }
  if (path === "/state") { res.writeHead(200, { ...nocache, "Content-Type": "application/json" }); return res.end(JSON.stringify(state())); }
  if (path === "/frame") {
    if (!frame) { res.writeHead(204, nocache); return res.end(); }
    res.writeHead(200, { ...nocache, "Content-Type": frame.mime }); return res.end(frame.png);
  }
  if (path === "/events") {
    res.writeHead(200, { ...nocache, "Content-Type": "text/event-stream", Connection: "keep-alive" });
    res.write(`data: ${JSON.stringify(state())}\n\n`);
    clients.add(res);
    const ping = setInterval(() => res.write(": ping\n\n"), 15000);
    req.on("close", () => { clearInterval(ping); clients.delete(res); });
    return;
  }
  res.writeHead(404, nocache); res.end("not found");
});

// dsh may restart the MCP server; the old process can still hold the port for a moment.
function listen() { server.listen(PORT, "127.0.0.1"); }
server.on("error", (e) => { if (e.code === "EADDRINUSE") setTimeout(listen, 3000); else console.error("obscura-live:", e.message); });
listen();
