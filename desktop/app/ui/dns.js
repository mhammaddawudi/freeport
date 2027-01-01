// The DNS tab, as on Android: the way out for when the internet is cut. Its
// servers, a scan for the DNS servers that work here, and a connect bar.
"use strict";

const Dns = (() => {
  const PROTOCOL = "dns";
  const { node, call, ltr, menuButton, closeMenu, readQr } = V2ray.kit;
  const view = { data: null, timer: null, shown: "" };
  const el = (id) => document.getElementById(id);

  // The session the window shows belongs to this tab when DNS carries it.
  function owns(status = state.status) {
    if (status.phase === "idle") return false;
    return (status.protocol || (state.settings && state.settings.protocol)) === PROTOCOL;
  }

  function button(label, run) {
    const made = node("button", "chip", label);
    made.type = "button";
    made.addEventListener("click", run);
    return made;
  }

  // ---- Servers ----

  async function add(text) {
    const count = await call("dns_add", { text });
    if (count === undefined) return;
    toast(count > 0 ? tf("dns_added", count) : t("dns_nothing_added"));
    await refresh();
  }

  async function paste() {
    const text = await call("clipboard_text");
    if (!text || !text.trim()) return toast(t("dns_nothing_added"));
    await add(text);
  }

  async function select(zone) {
    if ((view.data.selected || null) === zone) return;
    await call("dns_select", { zone });
    await refresh();
  }

  async function remove(zone) {
    await call("dns_remove", { zone });
    await refresh();
  }

  function chosen() {
    const { own, public: shared, selected } = view.data;
    return [...own, ...shared].find((server) => server.zone === selected) || null;
  }

  function row(title, hint, on, choose, menu) {
    const made = node("div", `config-row pool${on ? " chosen" : ""}`);
    made.tabIndex = 0;
    made.setAttribute("role", "radio");
    made.setAttribute("aria-checked", String(on));
    const text = node("span", "grow");
    text.append(node("div", "config-name", title));
    if (hint) text.append(node("div", "hint", hint));
    made.append(node("i", "pick"), text);
    if (menu) made.append(menuButton(menu));
    made.addEventListener("click", choose);
    made.addEventListener("keydown", (event) => {
      if (event.target !== made || (event.key !== "Enter" && event.key !== " ")) return;
      event.preventDefault();
      choose();
    });
    return made;
  }

  function group(title, servers, removable) {
    const card = node("div", "card group");
    card.append(node("div", "title group-head", title));
    servers.forEach((server) => card.append(row(
      server.name, "", chosen() === server, () => select(server.zone),
      removable ? () => [[t("dns_remove"), () => remove(server.zone), true]] : null,
    )));
    return card;
  }

  // ---- The page ----

  function aboutCard() {
    const card = node("div", "card");
    const actions = node("div", "dns-actions");
    actions.append(button(t("dns_paste"), paste), button(t("configs_menu_scan"), () => el("dns-file").click()));
    card.append(node("div", "title", t("dns_title")), node("div", "hint", t("dns_about")), actions);
    return card;
  }

  function scanWords(scan) {
    if (!scan) return t("dns_scan_about");
    if (scan.running) return tf("dns_scan_running", scan.found);
    if (scan.failed) return t("dns_scan_failed");
    return scan.found > 0 ? tf("dns_scan_done", scan.found) : t("dns_scan_none");
  }

  function scanCard(scan) {
    const running = !!scan && scan.running;
    const card = node("div", "card");
    const words = node("div", `hint${scan && !running && scan.found > 0 ? " good" : ""}`, scanWords(scan));
    words.setAttribute("aria-live", "polite");
    card.append(node("div", "title", t("dns_scan_title")), words);
    if (running) {
      const meter = node("div", "dns-meter");
      const fill = node("i");
      fill.style.width = `${scan.total ? Math.min(100, (scan.done / scan.total) * 100) : 0}%`;
      meter.append(fill);
      card.append(meter);
    }
    const actions = node("div", "dns-actions");
    actions.append(button(t(running ? "dns_scan_stop" : "dns_scan_start"), async () => {
      await call("dns_scan");
      setTimeout(refresh, 200);
    }));
    card.append(actions);
    return card;
  }

  function render() {
    renderBar();
    if (!view.data) return;
    // Rebuilt only when something changed, so a click or the keyboard never loses its place.
    const now = JSON.stringify([view.data, document.documentElement.lang]);
    if (now === view.shown || !el("v2-menu").hidden) return;
    view.shown = now;
    const { own, public: shared, scan } = view.data;
    const auto = node("div", "card group");
    auto.append(row(t("dns_auto"), t("dns_auto_desc"), !chosen(), () => select(null)));
    const cards = [aboutCard(), scanCard(scan), auto];
    if (own.length) cards.push(group(t("dns_own"), own, true));
    if (shared.length) {
      const card = group(t("dns_public"), shared, false);
      card.append(node("div", "hint group-head", t("dns_public_note")));
      cards.push(card);
    }
    el("dns-page").replaceChildren(...cards);
  }

  // ---- The connect bar ----

  function renderBar() {
    const status = state.status;
    const mine = owns(status);
    const connected = mine && status.phase === "connected";
    const busy = mine && !connected;
    const bar = el("dns-bar");
    bar.classList.toggle("connected", connected);
    bar.classList.toggle("busy", busy);
    el("dns-bar-state").textContent = t(connected ? "configs_status_connected" : busy ? "configs_status_connecting" : "configs_status_off");
    const pick = view.data && chosen();
    const parts = [(connected && status.config) || (pick ? pick.name : t("dns_auto"))];
    if (connected && status.latency_ms != null) parts.push(ltr(`${status.latency_ms} ms`));
    if (busy && status.phase === "reconnecting" && status.reason) parts.push(status.reason);
    el("dns-bar-detail").textContent = parts.join(" · ");
    const press = el("dns-connect");
    press.setAttribute("aria-label", t(connected ? "disconnect" : busy ? "configs_cancel" : "connect"));
    press.title = press.getAttribute("aria-label");
    press.classList.toggle("on", connected);
    press.classList.toggle("busy", busy);
  }

  async function press() {
    if (owns()) return call("disconnect");
    await saveSettings({ ...state.settings, protocol: PROTOCOL }, false);
    return call("connect");
  }

  // ---- Refresh ----

  async function refresh() {
    view.data = await invoke("dns_view").catch(() => view.data);
    render();
  }

  // Polls while the tab is open: a scan runs in the background.
  function visible(showing) {
    clearInterval(view.timer);
    view.timer = null;
    if (!showing) return closeMenu();
    refresh();
    view.timer = setInterval(refresh, 1000);
  }

  function init() {
    el("dns-connect").addEventListener("click", press);
    el("dns-file").addEventListener("change", async (event) => {
      const text = await readQr(event.target.files[0]);
      event.target.value = "";
      if (text) await add(text);
    });
  }

  return { init, visible, owns, render, renderBar };
})();
