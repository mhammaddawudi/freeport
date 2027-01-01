// Binds the page to the engine: status events in, commands out.
"use strict";

const { invoke } = window.__TAURI__.core;
const { listen } = window.__TAURI__.event;

// Android's order: Automatic, then Cloudflare's carriers.
const PROTOCOLS = [
  { id: "auto", name: "auto", desc: "auto_desc", glyph: "sparkle" },
  { id: "masque-h3", name: "MASQUE", desc: "h3_desc", glyph: "h3" },
  { id: "masque-h2", name: "MASQUE H2", desc: "h2_desc", glyph: "h2" },
  { id: "wire-guard", name: "WireGuard", desc: "wg_desc", glyph: "serpent" },
  { id: "gool", name: "Warp in Warp", desc: "gool_desc", glyph: "cloud" },
  { id: "psiphon", name: "Psiphon", desc: "psiphon_desc", glyph: "letterP" },
  { id: "tor", name: "Tor", desc: "tor_desc", glyph: "onion" },
];
// Psiphon, Tor and V2Ray leave on their own: region unlock has nothing to ride on.
const DIRECT = ["psiphon", "tor", "mine", "v2ray", "dns"];
// Direct protocols that leave where their servers are; Psiphon can be told where to leave.
const NO_REGION = DIRECT.filter((protocol) => protocol !== "psiphon");
const COUNTRIES = ["", "DE", "NL", "GB", "FR", "US", "CA", "AU", "SE", "FI", "CH", "AT", "SG", "JP"];
const NOIZE = {
  wg: ["amnezia", "off", "light", "balanced", "aggressive"],
  masque: ["off", "light", "firewall", "gfw"],
};
const IP_VERSIONS = ["v4", "v6", "both"];
const PREFS_KEY = "freeport.prefs";

const state = { status: { phase: "idle" }, settings: null, traffic: null, rates: { up: 0, down: 0 }, connectedAt: null, tab: "home", reach: {}, probing: false };
const $ = (id) => document.getElementById(id);

// Language and theme are this window's own choices, kept in its storage.
function loadPrefs() {
  try {
    return JSON.parse(localStorage.getItem(PREFS_KEY)) || {};
  } catch {
    return {};
  }
}
function savePrefs(prefs) {
  try {
    localStorage.setItem(PREFS_KEY, JSON.stringify(prefs));
  } catch {
    /* storage unavailable: the choice lasts for this run */
  }
}
function guessLanguage() {
  const tag = (navigator.language || "en").toLowerCase();
  if (tag.startsWith("fa")) return "fa";
  if (tag.startsWith("ckb")) return "ckb";
  if (tag.startsWith("ku") || tag.startsWith("kmr")) return "kmr";
  if (tag.startsWith("zh")) return "zh";
  if (tag.startsWith("ru")) return "ru";
  return "en";
}
function applyTheme(choice) {
  const dark = choice === "dark" || (choice === "system" && !window.matchMedia("(prefers-color-scheme: light)").matches);
  document.documentElement.dataset.theme = dark ? "dark" : "light";
  WarpField.repaint();
  Portal.repaint();
}

function toast(text) {
  const node = $("toast");
  node.textContent = text;
  node.hidden = false;
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => { node.hidden = true; }, 3200);
}

function capitalize(word) {
  return word.charAt(0).toUpperCase() + word.slice(1);
}
function formatDuration(seconds) {
  const h = Math.floor(seconds / 3600);
  const m = Math.floor((seconds % 3600) / 60);
  const s = seconds % 60;
  const two = (n) => String(n).padStart(2, "0");
  return h > 0 ? `${h}:${two(m)}:${two(s)}` : `${two(m)}:${two(s)}`;
}
function countryName(code) {
  if (!code) return t("region_any");
  try {
    return new Intl.DisplayNames([document.documentElement.lang || "en"], { type: "region" }).of(code) || code;
  } catch {
    return code;
  }
}

// Home's own choice; V2Ray connects from its own tab.
function homeProtocol() {
  return (state.settings && state.settings.home_protocol) || "auto";
}

// What Home shows: a V2Ray or DNS session belongs to its own tab.
function homeStatus() {
  return V2ray.owns() || Dns.owns() ? { phase: "idle" } : state.status;
}

function countryRow(code, extra = "") {
  const node = document.createElement("span");
  node.className = "country-row";
  node.innerHTML = `<span class="flag">${flagSvg(code)}</span><span class="name"></span>${extra}`;
  node.querySelector(".name").textContent = countryName(code);
  return node;
}

// The exit country: one row with the chosen one, opening a list below it.
function renderCountries() {
  const s = state.settings;
  if (!s) return;
  const chosen = s.exit_country || "";
  const on = !!s.region_unlock && !NO_REGION.includes(homeProtocol());
  $("region-flag").innerHTML = flagSvg(on ? chosen : "");
  $("region").classList.toggle("open", on);
  if (!on) toggleCountries(false);
  $("country-current").replaceChildren(countryRow(chosen, `<i class="chev" aria-hidden="true"></i>`));
  $("countries").replaceChildren(...COUNTRIES.map((code) => {
    const option = document.createElement("button");
    option.type = "button";
    option.className = `country${code === chosen ? " chosen" : ""}`;
    option.setAttribute("role", "option");
    option.setAttribute("aria-selected", String(code === chosen));
    option.append(countryRow(code, code === chosen ? `<i class="tick" aria-hidden="true"></i>` : ""));
    option.addEventListener("click", () => {
      toggleCountries(false);
      saveSettings({ ...state.settings, exit_country: code, region_unlock: true }, false).then(reconnectPsiphon);
    });
    return option;
  }));
}

function toggleCountries(open = $("countries").hidden) {
  $("countries").hidden = !open;
  $("country-current").setAttribute("aria-expanded", String(open));
  $("country-picker").classList.toggle("expanded", open);
  if (open) $("countries").querySelector(".chosen")?.scrollIntoView({ block: "nearest" });
}

// ---- Home ----

function renderStatus() {
  const s = homeStatus();
  const connected = s.phase === "connected";
  setHeadline(t(`state_${s.phase}`), connected);
  const detail = $("detail");
  detail.classList.toggle("bad", s.phase === "reconnecting");
  detail.textContent = s.phase === "reconnecting" ? s.reason || "" : s.protocol_name ? `${s.protocol_name}${s.via_auto ? " · " + t("auto") : ""}${s.relayed ? " · Psiphon" : ""}` : "";
  $("portal").setAttribute("aria-label", connected ? t("disconnect") : s.phase === "idle" ? t("connect") : t("cancel"));
  $("stats").classList.toggle("open", connected);
  $("stat-ping").textContent = s.latency_ms != null ? String(s.latency_ms) : "—";
  $("ping-box").className = `stat ${pingTone(s.latency_ms)}`;
  // As on Android: under the title, only where the session came out.
  const exit = connected ? s.exit_country : null;
  $("region-sub").hidden = !exit;
  $("region-sub").textContent = exit ? countryName(exit) : "";
  state.connectedAt = connected && s.connected_secs != null ? Date.now() - s.connected_secs * 1000 : null;
  renderTimer();
  renderV2Card(s.phase);
  renderProtocols();
  Portal.setPhase(s.phase);
  WarpField.setMood(moodOf(s.phase));
  V2ray.renderBar();
  Dns.renderBar();
}

// The way to the free public V2Ray configs: aside while connected, and offered
// as the way out when connecting drags on or fails.
const DOUBT_MS = 12000;

function renderV2Card(phase) {
  const searching = ["preparing", "scanning", "connecting"].includes(phase);
  if (!searching) state.searchingSince = null;
  else if (!state.searchingSince) state.searchingSince = Date.now();
  const urgent = phase === "reconnecting" || (searching && Date.now() - state.searchingSince >= DOUBT_MS);
  const card = $("v2-card");
  card.hidden = phase === "connected";
  card.classList.toggle("urgent", urgent);
  $("v2-card-title").textContent = t(urgent ? "home_v2ray_stuck_title" : "home_v2ray_title");
  $("v2-card-desc").textContent = t(urgent ? "home_v2ray_stuck_desc" : "home_v2ray_desc");
}

function renderTimer() {
  $("timer").classList.toggle("on", !!state.connectedAt);
  $("timer-text").textContent = state.connectedAt ? formatDuration(Math.floor((Date.now() - state.connectedAt) / 1000)) : "";
}

// The headline slides up into place when it changes, as on Android.
function setHeadline(text, connected) {
  const node = $("headline");
  node.classList.toggle("connected", connected);
  if (node.textContent === text) return;
  node.textContent = text;
  node.classList.remove("enter");
  void node.offsetWidth;
  node.classList.add("enter");
}

function pingTone(ms) {
  if (ms == null) return "faint";
  return ms < 150 ? "mint" : ms < 400 ? "amber" : "rose";
}

function splitRate(bytesPerSecond) {
  const kb = bytesPerSecond / 1024;
  return kb >= 1024 ? [(kb / 1024).toFixed(1), "MB/s"] : [String(Math.round(kb)), "KB/s"];
}

function hydrateGlyphs(root = document) {
  root.querySelectorAll("i[data-glyph]").forEach((node) => { node.innerHTML = Glyphs.svg(node.dataset.glyph); });
}

function protocolName(p) {
  return p.id === "auto" ? t("auto") : p.name;
}

function glyphTile(p) {
  return `<span class="tile">${Glyphs.svg(p.glyph, 1.6)}</span>`;
}

function statusDot(live) {
  return `<span class="status-dot ${live ? "live" : "rising"}"></span>`;
}

// One folding row: closed it shows the choice, open it lists every protocol.
function renderProtocols() {
  const chosenId = homeProtocol();
  const chosen = PROTOCOLS.find((p) => p.id === chosenId) || PROTOCOLS[0];
  const home = homeStatus();
  const phase = home.phase;
  const active = phase !== "idle" && phase !== "disconnecting" ? home.protocol : null;
  const live = phase === "connected";

  const head = $("picker-head");
  const picked = chosen.id === "auto" && active && active !== "auto" ? PROTOCOLS.find((p) => p.id === active) : null;
  head.innerHTML = `${glyphTile(chosen)}<span class="name"></span>${picked ? `<span class="sep">·</span><span class="picked"></span>` : ""}${active ? statusDot(live) : ""}<span class="grow"></span><span class="chevron">${Glyphs.svg("chevron", 2)}</span>`;
  head.querySelector(".name").textContent = protocolName(chosen);
  if (picked) head.querySelector(".picked").textContent = picked.name;
  head.classList.add("lit");

  $("protocols").replaceChildren(
    ...PROTOCOLS.map((p) => {
      const row = document.createElement("button");
      row.className = `protocol${p.id === chosen.id ? " lit" : ""}`;
      row.setAttribute("role", "radio");
      row.setAttribute("aria-checked", String(p.id === chosen.id));
      row.title = t(p.desc);
      row.innerHTML = `${glyphTile(p)}<span class="grow line"><span class="name"></span>${active === p.id ? statusDot(live) : ""}</span>${pingLabel(p.id)}<span class="mark"></span>`;
      row.querySelector(".name").textContent = protocolName(p);
      row.addEventListener("click", () => { setPicker(false); chooseProtocol(p.id); });
      return row;
    }),
  );
}

// The last round trip on this network: green when quick, amber when slow, a dash when it did not answer.
function pingLabel(id) {
  if (!PINGED.includes(id)) return "";
  const ms = state.reach[id];
  if (ms === undefined) return state.probing ? `<span class="ping faint">…</span>` : "";
  if (ms < 0) return `<span class="ping bad">—</span>`;
  return `<span class="ping ${ms <= 400 ? "good" : "slow"}">${ms} ms</span>`;
}

const PINGED = ["masque-h3", "masque-h2", "wire-guard"];

async function pollReach() {
  try {
    const [pairs, probing] = await invoke("protocol_reach");
    state.reach = Object.fromEntries(pairs);
    state.probing = probing;
    renderProtocols();
  } catch (_) {}
  if ($("picker").classList.contains("open") && (state.probing || state.status.phase !== "idle")) setTimeout(pollReach, 1000);
}

async function renderLan() {
  const rows = $("lan-rows");
  if (!state.settings || !state.settings.lan_share) return rows.replaceChildren();
  const [ip, socks, http] = await invoke("lan_info").catch(() => [null, 10808, 10809]);
  rows.replaceChildren(
    ...[["SOCKS5", socks], ["HTTP", http]].map(([kind, port]) => {
      const row = document.createElement("button");
      row.className = "row lan";
      const address = ip ? `${ip}:${port}` : t("lan_no_wifi");
      row.innerHTML = `<span class="grow title"></span><span class="ping ${ip ? "good" : "slow"}"></span>`;
      row.querySelector(".title").textContent = kind;
      row.querySelector(".ping").textContent = address;
      if (ip) row.addEventListener("click", async () => { await navigator.clipboard.writeText(address).catch(() => {}); toast(t("copied")); });
      return row;
    }),
  );
}

function setPicker(open) {
  if (open && !$("picker").classList.contains("open")) {
    invoke("probe_protocols").catch(() => {});
    setTimeout(pollReach, 150);
  }
  $("picker").classList.toggle("open", open);
  $("picker-body").classList.toggle("open", open);
  $("picker-head").setAttribute("aria-expanded", String(open));
}

// Choosing on Home never touches a V2Ray or DNS session; it moves a Home one.
async function chooseProtocol(id) {
  if (!state.settings || homeProtocol() === id) return;
  const homeLive = homeStatus().phase !== "idle";
  const tabLive = V2ray.owns() || Dns.owns();
  await saveSettings({ ...state.settings, home_protocol: id, protocol: tabLive ? state.settings.protocol : id }, false);
  if (homeLive) await invoke("connect").catch((e) => toast(String(e)));
}

// Home's button: starts Home's protocol, replacing a V2Ray session if one runs.
async function toggle() {
  try {
    if (homeStatus().phase !== "idle") {
      await invoke("disconnect");
      return;
    }
    if (state.settings.protocol !== homeProtocol()) await saveSettings({ ...state.settings, protocol: homeProtocol() }, false);
    await invoke("connect");
  } catch (error) {
    toast(String(error));
  }
}

// ---- Settings ----

function fillSelect(select, values, label) {
  select.replaceChildren(...values.map((value) => new Option(label(value), value)));
}

function renderSettings() {
  PerApp.render();
  renderLan();
  const s = state.settings;
  if (!s) return;
  const transport = homeProtocol() === "wire-guard" || homeProtocol() === "gool" ? "wg" : "masque";
  fillSelect(document.querySelector('[data-setting="noize"]'), NOIZE[transport], (v) => (v === "amnezia" ? "AmneziaWG" : v === "gfw" ? "GFW" : capitalize(v)));
  document.querySelectorAll("[data-setting]").forEach((input) => {
    const value = s[input.dataset.setting];
    if (input.type === "checkbox") input.checked = !!value;
    else input.value = value ?? "";
  });
  if (!NOIZE[transport].includes(s.noize)) document.querySelector('[data-setting="noize"]').value = NOIZE[transport][0];
  $("unlock").checked = s.region_unlock;
  $("noize-row").classList.toggle("muted", !!s.auto_tune);
  const direct = NO_REGION.includes(homeProtocol());
  $("unlock").disabled = direct;
  $("unlock").closest(".card, .row, label")?.classList.toggle("muted", direct);
  renderCountries();
  Choices.syncAll();
}

function readSettings() {
  const next = { ...state.settings };
  document.querySelectorAll("[data-setting]").forEach((input) => {
    const key = input.dataset.setting;
    if (input.type === "checkbox") next[key] = input.checked;
    else if (input.type === "number") next[key] = Number(input.value);
    else next[key] = input.value.trim();
  });
  return next;
}

// Settings the session reads at connect: a change reconnects a live session.
const SESSION_KEYS = ["noize", "ip_version", "fetch_ech", "fragment", "keepalive_secs", "pinned_peer", "auto_tune"];

/** Psiphon picks its exit when it starts: a live Psiphon session starts again for a new region. */
async function reconnectPsiphon() {
  const s = homeStatus();
  if (homeProtocol() === "psiphon" && s.phase !== "idle") await invoke("connect").catch((e) => toast(String(e)));
}

async function applySettings(next) {
  const before = state.settings;
  await saveSettings(next);
  const changed = SESSION_KEYS.some((key) => before[key] !== state.settings[key]);
  if (changed && state.status.phase === "connected") await invoke("connect").catch((e) => toast(String(e)));
}

async function saveSettings(next, announce = true) {
  try {
    state.settings = await invoke("save_settings", { settings: next });
    $("bind-error").hidden = true;
    renderSettings();
    renderProtocols();
    if (announce) toast(t("saved"));
  } catch (error) {
    toast(String(error));
    renderSettings();
  }
}

// ---- Logs ----

async function refreshLogs() {
  if (state.tab !== "logs") return;
  const box = $("logs");
  const following = box.scrollTop + box.clientHeight >= box.scrollHeight - 30;
  const lines = await invoke("logs", { limit: 400 }).catch(() => []);
  box.replaceChildren(
    ...lines.map((line) => {
      const row = document.createElement("div");
      const kind = line.level === "info" && line.text.startsWith("[+]") ? "good" : line.level;
      row.className = kind;
      const time = document.createElement("time");
      time.textContent = new Date(line.at).toLocaleTimeString([], { hour12: false });
      row.append(time, line.text);
      return row;
    }),
  );
  if (following) box.scrollTop = box.scrollHeight;
}

// ---- Traffic ----

async function refreshTraffic() {
  if (homeStatus().phase !== "connected") {
    state.traffic = null;
    return;
  }
  const now = await invoke("traffic").catch(() => null);
  if (!now) return;
  if (state.traffic) {
    state.rates = { up: Math.max(0, now.up - state.traffic.up), down: Math.max(0, now.down - state.traffic.down) };
  }
  state.traffic = now;
  const [down, downUnit] = splitRate(state.rates.down);
  const [up, upUnit] = splitRate(state.rates.up);
  $("stat-down").textContent = down;
  $("unit-down").textContent = downUnit;
  $("stat-up").textContent = up;
  $("unit-up").textContent = upUnit;
}

// ---- Wiring ----

function showTab(tab) {
  state.tab = tab;
  document.querySelectorAll(".tabbar button").forEach((b) => b.classList.toggle("active", b.dataset.tab === tab));
  ["home", "v2ray", "dns", "settings", "logs"].forEach((name) => {
    const section = $(`tab-${name}`);
    const showing = name === tab;
    if (showing && section.hidden) {
      section.classList.remove("enter");
      void section.offsetWidth;
      section.classList.add("enter");
    }
    section.hidden = !showing;
  });
  V2ray.visible(tab === "v2ray");
  Dns.visible(tab === "dns");
  if (tab === "v2ray" && !loadPrefs().configsSeen) savePrefs({ ...loadPrefs(), configsSeen: true });
  markConfigs();
  if (tab === "logs") refreshLogs().then(() => { $("logs").scrollTop = $("logs").scrollHeight; });
}

// A dot on the V2Ray tab until it was opened once.
function markConfigs() {
  document.querySelector('.tabbar [data-tab="v2ray"]').classList.toggle("marked", !loadPrefs().configsSeen);
}

function placeFieldFocus() {
  const rect = $("portal").getBoundingClientRect();
  const visible = state.tab === "home" && rect.width > 0;
  WarpField.setFocus(visible ? { x: rect.left + rect.width / 2, y: rect.top + rect.height / 2 } : null);
}

function wire(prefs) {
  $("portal").addEventListener("click", toggle);
  $("picker-head").addEventListener("click", () => setPicker(!$("picker").classList.contains("open")));
  document.querySelectorAll(".tabbar button").forEach((b) => b.addEventListener("click", () => { showTab(b.dataset.tab); placeFieldFocus(); }));
  document.querySelectorAll("[data-link]").forEach((b) => b.addEventListener("click", () => invoke("open_link", { url: b.dataset.link }).catch((e) => toast(String(e)))));
  $("v2-card").addEventListener("click", () => { V2ray.showPublic(); showTab("v2ray"); placeFieldFocus(); });
  markConfigs();
  $("country-current").addEventListener("click", () => toggleCountries());
  document.addEventListener("click", (e) => { if (!$("country-picker").contains(e.target)) toggleCountries(false); });
  document.addEventListener("keydown", (e) => { if (e.key === "Escape") toggleCountries(false); });
  $("unlock").addEventListener("change", (e) => saveSettings({ ...state.settings, region_unlock: e.target.checked }, false).then(reconnectPsiphon));
  $("save").addEventListener("click", () => applySettings(readSettings()));
  $("apply-network").addEventListener("click", () => applySettings(readSettings()));
  document.querySelector('[data-setting="tun"]').addEventListener("change", () => saveSettings(readSettings(), false));
  document.querySelector('[data-setting="lan_share"]').addEventListener("change", async () => { await saveSettings(readSettings(), false); renderLan(); });
  document.querySelector('[data-setting="auto_tune"]').addEventListener("change", () => saveSettings(readSettings(), false));
  document.querySelector('[data-setting="system_proxy"]').addEventListener("change", () => saveSettings(readSettings(), false));
  $("copy-logs").addEventListener("click", async () => {
    await navigator.clipboard.writeText($("logs").innerText).catch(() => {});
    toast(t("copied"));
  });
  $("language").addEventListener("change", (e) => {
    savePrefs({ ...loadPrefs(), language: e.target.value });
    applyLanguage(e.target.value);
    fillStaticSelects();
    PerApp.render();
    renderCountries();
    renderStatus();
    V2ray.render();
    Dns.render();
  });
  $("theme").addEventListener("change", (e) => {
    savePrefs({ ...loadPrefs(), theme: e.target.value });
    applyTheme(e.target.value);
  });
  window.matchMedia("(prefers-color-scheme: light)").addEventListener("change", () => applyTheme(loadPrefs().theme || "system"));
  document.querySelector("main").addEventListener("scroll", placeFieldFocus, { passive: true });
  window.addEventListener("resize", placeFieldFocus);
  $("language").value = prefs.language;
  $("theme").value = prefs.theme;
}

function fillStaticSelects() {
  fillSelect(document.querySelector('[data-setting="ip_version"]'), IP_VERSIONS, (v) => ({ v4: "IPv4", v6: "IPv6", both: "IPv4 + IPv6" })[v]);
  fillSelect($("language"), Object.keys(LANGUAGES), (v) => LANGUAGES[v].label);
  fillSelect($("theme"), ["system", "dark", "light"], (v) => t(`theme_${v}`));
  const prefs = loadPrefs();
  $("language").value = prefs.language || guessLanguage();
  $("theme").value = prefs.theme || "system";
  renderSettings();
  Choices.syncAll();
}

async function start() {
  if (LITE) document.body.classList.add("lite");
  hydrateGlyphs();
  const prefs = { language: guessLanguage(), theme: "system", ...loadPrefs() };
  applyLanguage(prefs.language);
  applyTheme(prefs.theme);
  const snapshot = await invoke("snapshot");
  state.settings = snapshot.settings;
  state.status = snapshot.status;
  $("version").textContent = `v${snapshot.version}`;
  PerApp.init({ invoke, toast, settings: () => state.settings, save: (next) => saveSettings(next, false), connected: () => state.status.phase === "connected" });
  if (snapshot.bind_error) {
    const box = $("bind-error");
    box.hidden = false;
    box.textContent = `${t("port_busy")} (${snapshot.bind_error})`;
  }
  fillStaticSelects();
  wire(prefs);
  V2ray.init();
  Dns.init();
  renderStatus();
  requestAnimationFrame(placeFieldFocus);
  await listen("status", (event) => {
    state.status = event.payload;
    renderStatus();
  });
  setInterval(() => { renderTimer(); renderV2Card(homeStatus().phase); refreshTraffic(); }, 1000);
  setInterval(refreshLogs, 1500);
}

start().catch((error) => toast(String(error)));
