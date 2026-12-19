const JSON_HEADERS = { "content-type": "application/json; charset=utf-8" };

async function telegram(env, method, payload) {
  const response = await fetch("https://api.telegram.org/bot" + env.TELEGRAM_BOT_TOKEN + "/" + method, {
    method: "POST", headers: JSON_HEADERS, body: JSON.stringify(payload)
  });
  const data = await response.json();
  if (!response.ok || !data.ok) throw new Error(data.description || "Telegram API error");
  return data.result;
}
async function send(env, chatId, text) {
  return telegram(env, "sendMessage", { chat_id: chatId, text: String(text).slice(0, 4000), disable_web_page_preview: true });
}
function parseCommand(text) {
  const m = String(text || "").trim().match(/^\/([a-z_]+)(?:@[a-zA-Z0-9_]+)?(?:\s+([\s\S]*))?$/);
  return m ? { command: m[1].toLowerCase(), prompt: (m[2] || "").trim() } : null;
}
async function dispatch(env, payload) {
  const url = "https://api.github.com/repos/" + env.GITHUB_OWNER + "/" + env.GITHUB_REPO + "/dispatches";
  const r = await fetch(url, { method: "POST", headers: {
    authorization: "Bearer " + env.GITHUB_DISPATCH_TOKEN, accept: "application/vnd.github+json",
    "content-type": "application/json", "x-github-api-version": "2022-11-28", "user-agent": "whats-krdrx-telegram-agent"
  }, body: JSON.stringify({ event_type: "telegram_command", client_payload: payload }) });
  if (r.status !== 204) throw new Error("GitHub dispatch failed (" + r.status + "): " + (await r.text()).slice(0, 250));
}
async function getStatus(env, chatId) {
  const url = "https://api.github.com/repos/" + env.GITHUB_OWNER + "/" + env.GITHUB_REPO + "/actions/runs?per_page=1";
  const r = await fetch(url, { headers: { authorization: "Bearer " + env.GITHUB_DISPATCH_TOKEN, accept: "application/vnd.github+json", "x-github-api-version": "2022-11-28" } });
  if (!r.ok) throw new Error("GitHub status API HTTP " + r.status);
  const data = await r.json(), run = data.workflow_runs && data.workflow_runs[0];
  await send(env, chatId, run ? "Workflow terakhir: " + run.name + "\nStatus: " + run.status + "\nHasil: " + (run.conclusion || "berjalan") + "\nBranch: " + run.head_branch + "\n" + run.html_url : "Belum ada workflow.");
}
export default {
  async fetch(request, env) {
    if (request.method !== "POST") return Response.json({ ok: true, service: "Whats-Krdrx Telegram bridge" });
    if (request.headers.get("X-Telegram-Bot-Api-Secret-Token") !== env.TELEGRAM_WEBHOOK_SECRET) return Response.json({ ok: false }, { status: 401 });
    let update;
    try { update = await request.json(); } catch { return Response.json({ ok: false }, { status: 400 }); }
    const m = update.message;
    if (!m || !m.from || !m.chat || m.chat.type !== "private") return Response.json({ ok: true, ignored: true });
    if (String(m.from.id) !== String(env.AUTHORIZED_TELEGRAM_USER_ID)) return Response.json({ ok: true, ignored: true });
    const chatId = m.chat.id, parsed = parseCommand(m.text);
    if (!parsed) { await send(env, chatId, "Gunakan /help untuk melihat perintah."); return Response.json({ ok: true }); }
    const allowed = ["start", "help", "status", "ask", "analyze", "fix", "build", "test"];
    if (!allowed.includes(parsed.command)) { await send(env, chatId, "Perintah tidak dikenal. Gunakan /help."); return Response.json({ ok: true }); }
    if (parsed.command === "start" || parsed.command === "help") {
      await send(env, chatId, "Whats-Krdrx AI Developer\n/start atau /help\n/status\n/ask <pertanyaan>\n/analyze <instruksi>\n/fix <masalah>\n/test\n/build\n\nPerubahan AI masuk branch terpisah dan draft PR. Tidak ada merge otomatis.");
      return Response.json({ ok: true });
    }
    if (parsed.command === "status") {
      try { await getStatus(env, chatId); } catch (e) { await send(env, chatId, "Gagal membaca status: " + e.message); }
      return Response.json({ ok: true });
    }
    if (["ask", "analyze", "fix"].includes(parsed.command) && !parsed.prompt) {
      await send(env, chatId, "Tambahkan instruksi setelah perintah."); return Response.json({ ok: true });
    }
    await send(env, chatId, "Perintah diterima. GitHub Actions sedang menyiapkan " + parsed.command + ".");
    try {
      await dispatch(env, { command: parsed.command, prompt: parsed.prompt.slice(0, 3000), chat_id: String(chatId), telegram_user_id: String(m.from.id), base_ref: env.TARGET_BRANCH || "openclaw/archive-v6-migration", update_id: String(update.update_id || "") });
    } catch (e) { await send(env, chatId, "Gagal mengirim pekerjaan ke GitHub: " + e.message); return Response.json({ ok: false }, { status: 502 }); }
    return Response.json({ ok: true, dispatched: true });
  }
};