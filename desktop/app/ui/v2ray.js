// The V2Ray tab, as on Android: the person's own configs and subscriptions
// on one page, Freeport's public pool on the other, and a connect bar of its
// own. It connects apart from Home's protocols.
"use strict";

const V2ray = (() => {
  const OWN = "mine";
  const POOL = "v2ray";
  const MANUAL = "manual";
  const QR_MAX = 1800;
  const SCAN_EDGE = 1400;
  const view = { page: "public", mine: null, pool: [], pinned: null, open: null, timer: null };
  const el = (id) => document.getElementById(id);

  function isV2ray(protocol) {
    return protocol === OWN || protocol === POOL;
  }

  // The session the window shows belongs to this tab when it carries a V2Ray protocol.
  function owns(status = state.status) {
    if (status.phase === "idle") return false;
    return isV2ray(status.protocol || (state.settings && state.settings.protocol));
  }

  function node(tag, className, text) {
    const made = document.createElement(tag);
    if (className) made.className = className;
    if (text != null) made.textContent = text;
    return made;
  }

  // Numbers with units stay left to right inside Persian and Kurdish text.
  function ltr(text) {
    return `\u2066${text}\u2069`;
  }

  function rate(kbps) {
    return ltr(kbps >= 1024 ? `${(kbps / 1024).toFixed(1)} MB/s` : `${kbps} KB/s`);
  }

  function bytes(count) {
    const units = ["B", "KB", "MB", "GB", "TB"];
    let value = count;
    let unit = 0;
    while (value >= 1024 && unit < units.length - 1) { value /= 1024; unit += 1; }
    return ltr(`${value.toFixed(value >= 10 || unit === 0 ? 0 : 1)} ${units[unit]}`);
  }

  function since(seconds) {
    if (!seconds) return t("configs_sub_never");
    return tf("configs_sub_updated", new Date(seconds * 1000).toLocaleString(document.documentElement.lang || "en", { dateStyle: "short", timeStyle: "short" }));
  }

  async function call(command, args) {
    try {
      return await invoke(command, args);
    } catch (error) {
      toast(String(error));
      return undefined;
    }
  }

  // ---- Popover menus and dialogs ----

  function closeMenu() {
    el("v2-menu").hidden = true;
    view.open = null;
  }

  function openMenu(anchor, items) {
    const menu = el("v2-menu");
    menu.replaceChildren(...items.filter(Boolean).map(([label, run, danger]) => {
      const item = node("button", `menu-item${danger ? " danger" : ""}`, label);
      item.type = "button";
      item.addEventListener("click", (event) => { event.stopPropagation(); closeMenu(); run(); });
      return item;
    }));
    menu.hidden = false;
    const box = anchor.getBoundingClientRect();
    const width = menu.offsetWidth;
    const height = menu.offsetHeight;
    const rtl = document.documentElement.dir === "rtl";
    const left = rtl ? box.left : box.right - width;
    menu.style.left = `${Math.max(8, Math.min(left, window.innerWidth - width - 8))}px`;
    const below = box.bottom + 4;
    menu.style.top = `${below + height > window.innerHeight - 8 ? Math.max(8, box.top - height - 4) : below}px`;
    view.open = anchor;
  }

  function menuButton(items) {
    const button = node("button", "dots");
    button.type = "button";
    button.setAttribute("aria-label", "⋯");
    button.innerHTML = "<span></span><span></span><span></span>";
    button.addEventListener("click", (event) => {
      event.stopPropagation();
      if (view.open === button) return closeMenu();
      openMenu(button, items());
    });
    return button;
  }

  function showDialog(build) {
    const sheet = el("v2-dialog");
    const box = node("div", "dialog-box");
    build(box, () => { sheet.hidden = true; });
    sheet.replaceChildren(box);
    sheet.hidden = false;
  }

  function askText(title, helper) {
    showDialog((box, close) => {
      const area = node("textarea", "dialog-text");
      area.placeholder = helper;
      area.spellcheck = false;
      const add = node("button", "primary", t("configs_add"));
      const cancel = node("button", "chip", t("configs_cancel"));
      add.addEventListener("click", async () => {
        add.disabled = true;
        close();
        await addText(area.value);
      });
      cancel.addEventListener("click", close);
      const actions = node("div", "dialog-actions");
      actions.append(cancel, add);
      box.append(node("div", "title", title), area, actions);
      setTimeout(() => area.focus(), 30);
    });
  }

  async function showQr(text) {
    if (text.length > QR_MAX) return toast(t("configs_qr_too_long"));
    const svg = await call("qr_svg", { text });
    if (!svg) return;
    showDialog((box, close) => {
      const art = node("div", "qr-art");
      art.innerHTML = svg;
      const done = node("button", "primary", t("configs_close"));
      done.addEventListener("click", close);
      box.append(node("div", "title", t("configs_qr_title")), art, done);
    });
  }

  async function copy(text) {
    await navigator.clipboard.writeText(text).catch(() => {});
    toast(t("copied"));
  }

  // ---- Adding ----

  async function addText(text) {
    if (!text || !text.trim()) return;
    const added = await call("mine_add", { text });
    if (!added) return;
    if (added.kind === "subscription") toast(tf("subs_added_sub", added.name, added.count));
    else if (added.kind === "configs") toast(tf("subs_added_configs", added.count));
    else if (added.kind === "failed") toast(tf("subs_failed", added.reason));
    else toast(t("subs_nothing"));
    await refresh();
    if (added.kind === "subscription" || added.kind === "configs") test([], null, false);
  }

  async function pasteClipboard() {
    const text = await call("clipboard_text");
    if (!text || !text.trim()) return toast(t("configs_clipboard_empty"));
    await addText(text);
  }

  async function scanFile(file) {
    const text = await readQr(file);
    if (text) await addText(text);
  }

  // Reads a picture into grey bytes; the QR code is found on the Rust side.
  async function readQr(file) {
    if (!file) return "";
    try {
      const bitmap = await createImageBitmap(file);
      const scale = Math.min(1, SCAN_EDGE / Math.max(bitmap.width, bitmap.height));
      const width = Math.max(1, Math.round(bitmap.width * scale));
      const height = Math.max(1, Math.round(bitmap.height * scale));
      const canvas = document.createElement("canvas");
      canvas.width = width;
      canvas.height = height;
      const context = canvas.getContext("2d", { willReadFrequently: true });
      context.fillStyle = "#fff";
      context.fillRect(0, 0, width, height);
      context.drawImage(bitmap, 0, 0, width, height);
      const rgba = context.getImageData(0, 0, width, height).data;
      const grey = new Array(width * height);
      for (let i = 0, p = 0; p < grey.length; i += 4, p += 1) {
        grey[p] = (rgba[i] * 299 + rgba[i + 1] * 587 + rgba[i + 2] * 114) / 1000 | 0;
      }
      const found = await call("qr_read", { width, height, grey });
      if (found && found.length) return found.join("\n");
    } catch (error) {
      /* not a picture: told below */
    }
    toast(t("configs_scan_none"));
    return "";
  }

  // ---- Testing and choosing ----

  function test(keys, source, speed) {
    call("mine_test", { keys, source, speed });
    setTimeout(refresh, 300);
  }

  async function select(key) {
    await call("mine_select", { key });
    await refresh();
  }

  async function updateOne(id) {
    const promise = call("mine_update", { id });
    setTimeout(refresh, 200);
    const error = await promise;
    if (error) toast(tf("subs_failed", error));
    await refresh();
    test([], id, false);
  }

  async function updateAll() {
    const promise = call("mine_update_all");
    setTimeout(refresh, 200);
    await promise;
    await refresh();
    test([], null, false);
  }

  function screenMenu() {
    return [
      [t("configs_menu_add_sub"), () => askText(t("configs_menu_add_sub"), "https://…")],
      [t("configs_menu_add_config"), () => askText(t("configs_menu_add_config"), t("configs_add_helper"))],
      [t("configs_menu_paste"), pasteClipboard],
      [t("configs_menu_scan"), () => el("v2-file").click()],
      [t("configs_update_all"), updateAll],
      [t("configs_ping_all"), () => test([], null, false)],
      [t("configs_speed_all"), () => test([], null, true)],
      [t("configs_remove_failed"), async () => { await call("mine_remove_failed"); refresh(); }, true],
    ];
  }

  // ---- My configs ----

  function delayLabel(config, testing) {
    if (testing.includes(config.key)) return node("span", "ping faint", "…");
    if (config.delay_ms == null) return node("span", "ping faint", "");
    if (config.delay_ms < 0) return node("span", "ping bad", t("configs_failed"));
    const speed = config.kbps > 0 ? ` · ${rate(config.kbps)}` : "";
    return node("span", `ping ${config.delay_ms <= 600 ? "good" : "slow"}`, `${ltr(`${config.delay_ms} ms`)}${speed}`);
  }

  function flagOf(country) {
    const flag = node("span", "flag");
    flag.innerHTML = flagSvg(country || "");
    return flag;
  }

  function radio(on) {
    return node("span", `mark${on ? " on" : ""}`);
  }

  function configRow(config, mine) {
    const row = node("div", `config-row${mine.selected === config.key ? " lit" : ""}`);
    row.tabIndex = 0;
    row.setAttribute("role", "radio");
    row.setAttribute("aria-checked", String(mine.selected === config.key));
    const name = node("span", "grow config-name", config.name);
    name.title = config.name;
    row.append(radio(mine.selected === config.key), flagOf(config.country), name, delayLabel(config, mine.testing),
      menuButton(() => [
        [t("configs_select"), () => select(config.key)],
        [t("configs_menu_ping"), () => test([config.key], null, false)],
        [t("configs_menu_speed"), () => test([config.key], null, true)],
        [t("configs_menu_qr"), () => showQr(config.raw)],
        [t("configs_menu_copy_link"), () => copy(config.raw)],
        [t("configs_menu_delete"), async () => { await call("mine_remove_config", { key: config.key }); refresh(); }, true],
      ]));
    const choose = () => select(config.key);
    row.addEventListener("click", choose);
    row.addEventListener("keydown", (event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); choose(); } });
    return row;
  }

  function usageLine(sub) {
    const usage = sub.usage;
    if (!usage) return "";
    const parts = [];
    const used = usage.up + usage.down;
    if (usage.total > 0) {
      parts.push(tf("configs_sub_usage", bytes(used), bytes(usage.total)));
      parts.push(tf("configs_sub_left", bytes(Math.max(0, usage.total - used))));
    } else {
      parts.push(t("configs_sub_unlimited"));
    }
    if (usage.expire > 0) {
      const days = Math.max(0, Math.ceil((usage.expire * 1000 - Date.now()) / 86400000));
      parts.push(tf("configs_sub_days_left", days));
    }
    return parts.join(" · ");
  }

  function subscriptionCard(sub, configs, mine) {
    const card = node("div", "card group");
    const head = node("div", "row group-head");
    const text = node("div", "grow");
    const updating = mine.updating.includes(sub.id);
    text.append(node("div", "title group-name", sub.name));
    const facts = [tf("configs_sub_count", configs.length), updating ? t("configs_sub_updating") : since(sub.updated_at)];
    text.append(node("div", "hint", facts.join(" · ")));
    const usage = usageLine(sub);
    if (usage) text.append(node("div", "hint", usage));
    if (sub.error && !updating) text.append(node("div", "hint bad", tf("subs_failed", sub.error)));
    head.append(text, menuButton(() => [
      [t("configs_menu_update"), () => updateOne(sub.id)],
      [t("configs_menu_ping"), () => test([], sub.id, false)],
      [t("configs_menu_speed"), () => test([], sub.id, true)],
      [t("configs_menu_qr"), () => showQr(sub.url)],
      [t("configs_menu_copy_link"), () => copy(sub.url)],
      [t("configs_menu_delete"), async () => { await call("mine_remove_subscription", { id: sub.id }); refresh(); }, true],
    ]));
    const auto = node("label", "row auto-row");
    const autoText = node("div", "grow");
    autoText.append(node("div", "small-title", t("configs_sub_auto")), node("div", "hint", tf("configs_sub_auto_desc", sub.interval_hours)));
    const toggle = node("label", "switch");
    const input = document.createElement("input");
    input.type = "checkbox";
    input.checked = sub.auto_update;
    input.addEventListener("change", async () => { await call("mine_set_auto", { id: sub.id, enabled: input.checked }); refresh(); });
    toggle.append(input, node("span"));
    auto.append(autoText, toggle);
    card.append(head, auto, ...configs.map((config) => configRow(config, mine)));
    return card;
  }

  function manualCard(configs, mine) {
    const card = node("div", "card group");
    const head = node("div", "row group-head");
    const text = node("div", "grow");
    text.append(node("div", "title group-name", t("configs_manual_group")), node("div", "hint", tf("configs_sub_count", configs.length)));
    head.append(text, menuButton(() => [
      [t("configs_menu_ping"), () => test(configs.map((c) => c.key), null, false)],
      [t("configs_menu_speed"), () => test(configs.map((c) => c.key), null, true)],
    ]));
    card.append(head, ...configs.map((config) => configRow(config, mine)));
    return card;
  }

  function autoCard(mine) {
    const card = node("div", `card auto-card${mine.selected == null ? " lit" : ""}`);
    card.tabIndex = 0;
    card.setAttribute("role", "radio");
    card.setAttribute("aria-checked", String(mine.selected == null));
    const text = node("div", "grow");
    text.append(node("div", "title", t("configs_auto")), node("div", "hint", t("configs_auto_desc")));
    const row = node("div", "row");
    row.append(radio(mine.selected == null), text);
    card.append(row);
    card.addEventListener("click", () => select(null));
    return card;
  }

  function renderMine() {
    const box = el("v2-mine");
    const mine = view.mine;
    if (!mine) return;
    el("v2-subtitle").textContent = tf("configs_subtitle", mine.configs.length, mine.subscriptions.length);
    if (!mine.configs.length && !mine.subscriptions.length) {
      const empty = node("div", "card empty");
      const actions = node("div", "dialog-actions");
      const addSub = node("button", "chip", t("configs_menu_add_sub"));
      addSub.addEventListener("click", () => askText(t("configs_menu_add_sub"), "https://…"));
      const paste = node("button", "chip", t("configs_menu_paste"));
      paste.addEventListener("click", pasteClipboard);
      const scan = node("button", "chip", t("configs_menu_scan"));
      scan.addEventListener("click", () => el("v2-file").click());
      actions.append(addSub, paste, scan);
      empty.append(node("div", "title", t("configs_empty")), node("div", "hint", t("configs_empty_hint")), actions);
      return box.replaceChildren(empty);
    }
    const cards = [autoCard(mine)];
    mine.subscriptions.forEach((sub) => cards.push(subscriptionCard(sub, mine.configs.filter((c) => c.source === sub.id), mine)));
    const manual = mine.configs.filter((c) => c.source === MANUAL);
    if (manual.length) cards.push(manualCard(manual, mine));
    box.replaceChildren(...cards);
  }

  // ---- Public pool ----

  function renderPool() {
    const box = el("v2-public");
    const note = node("div", "card note");
    note.append(node("div", "title", t("configs_public_title")), node("div", "hint", t("configs_pool_note")), node("div", "hint", t("configs_public_how")));
    if (!view.pool.length) {
      const empty = node("div", "card empty");
      empty.append(node("div", "hint", t("configs_pool_empty")));
      return box.replaceChildren(note, empty);
    }
    const list = node("div", "card group");
    // Automatic first: the pool picks; or one config, picked by hand.
    const auto = node("button", `config-row pool auto${view.pinned ? "" : " chosen"}`);
    const autoText = node("span", "grow");
    autoText.append(node("div", "config-name", t("auto")), node("div", "hint", t("configs_public_auto_hint")));
    auto.append(node("i", "pick"), autoText);
    auto.addEventListener("click", () => pick(null));
    list.append(auto);
    const live = owns() && state.status.phase === "connected" ? state.status.config : null;
    view.pool.forEach((listed) => {
      const chosen = view.pinned != null && listed.id === view.pinned;
      const row = node("button", `config-row pool${chosen ? " chosen" : ""}${listed.name === live ? " lit" : ""}`);
      const speed = listed.kbps > 0 ? ` · ${rate(listed.kbps)}` : "";
      row.append(node("i", "pick"), flagOf(listed.country), node("span", "grow config-name", listed.name),
        node("span", `ping ${listed.delay_ms <= 600 ? "good" : "slow"}`, listed.delay_ms > 0 ? `${ltr(`${listed.delay_ms} ms`)}${speed}` : ""));
      row.addEventListener("click", () => pick(listed.id));
      list.append(row);
    });
    box.replaceChildren(note, list);
  }

  async function pick(id) {
    if ((view.pinned || null) === (id || null)) return;
    view.pinned = id;
    renderPool();
    await invoke("public_pin", { id }).catch((e) => toast(String(e)));
    // A live public session moves to the pick at once.
    if (owns() && state.status.protocol === POOL) await invoke("connect").catch((e) => toast(String(e)));
  }

  // ---- The connect bar ----

  function target() {
    return view.page === "mine" ? OWN : POOL;
  }

  function renderBar() {
    const status = state.status;
    const mine = owns(status);
    const phase = mine ? status.phase : "idle";
    const connected = phase === "connected";
    const busy = mine && !connected && phase !== "idle";
    const bar = el("v2-bar");
    bar.classList.toggle("connected", connected);
    bar.classList.toggle("busy", busy);
    el("v2-bar-state").textContent = connected ? t("configs_status_connected") : busy ? t("configs_status_connecting") : t("configs_status_off");
    const parts = [];
    if (mine && status.protocol) parts.push(status.protocol === OWN ? t("configs_section_mine") : t("configs_section_public"));
    if (mine && status.config) parts.push(status.config);
    if (connected && status.latency_ms != null) parts.push(ltr(`${status.latency_ms} ms`));
    el("v2-bar-detail").textContent = mine ? parts.join(" · ") : view.page === "mine" ? t("configs_auto_desc") : t("configs_public_how");
    const button = el("v2-connect");
    button.setAttribute("aria-label", connected ? t("disconnect") : busy ? t("configs_cancel") : t("connect"));
    button.title = button.getAttribute("aria-label");
    button.classList.toggle("on", connected);
    button.classList.toggle("busy", busy);
  }

  async function press() {
    if (owns()) {
      await call("disconnect");
      return;
    }
    if (target() === OWN && view.mine && !view.mine.configs.length) return toast(t("configs_empty"));
    await saveSettings({ ...state.settings, protocol: target() }, false);
    await call("connect");
  }

  // ---- Refresh ----

  async function refresh() {
    const [mine, pool] = await Promise.all([invoke("mine_view").catch(() => null), view.page === "public" ? invoke("public_configs").catch(() => []) : Promise.resolve(view.pool)]);
    if (mine) view.mine = mine;
    view.pool = pool || [];
    if (view.page === "public") view.pinned = await invoke("public_pinned").catch(() => view.pinned);
    if (el("v2-menu").hidden) render();
  }

  function render() {
    if (view.page === "mine") renderMine();
    else renderPool();
    renderBar();
  }

  function showPage(page) {
    view.page = page;
    const pages = el("v2-pages");
    pages.style.setProperty("--i", page === "public" ? 0 : 1);
    pages.querySelectorAll(".opt").forEach((opt) => opt.classList.toggle("on", opt.dataset.page === page));
    el("v2-mine").hidden = page !== "mine";
    el("v2-public").hidden = page !== "public";
    refresh();
  }

  // The public pool comes first, unless the person's own configs carry the session now.
  function placeOnce() {
    if (view.placed) return;
    view.placed = true;
    showPage(state.status.protocol === OWN && owns() ? "mine" : "public");
  }

  function showPublic() {
    view.placed = true;
    showPage("public");
  }

  // Polls while the tab is open: tests and updates finish in the background.
  function visible(showing) {
    clearInterval(view.timer);
    view.timer = null;
    if (!showing) return closeMenu();
    placeOnce();
    refresh();
    view.timer = setInterval(refresh, 1500);
  }

  function init() {
    el("v2-pages").querySelectorAll(".opt").forEach((opt) => opt.addEventListener("click", () => showPage(opt.dataset.page)));
    el("v2-connect").addEventListener("click", press);
    el("v2-screen-menu").replaceWith(Object.assign(menuButton(screenMenu), { id: "v2-screen-menu" }));
    el("v2-file").addEventListener("change", (event) => { scanFile(event.target.files[0]); event.target.value = ""; });
    document.addEventListener("click", (event) => { if (!el("v2-menu").contains(event.target)) closeMenu(); });
    document.addEventListener("keydown", (event) => {
      if (event.key !== "Escape") return;
      closeMenu();
      el("v2-dialog").hidden = true;
    });
    el("v2-dialog").addEventListener("click", (event) => { if (event.target === el("v2-dialog")) el("v2-dialog").hidden = true; });
    window.addEventListener("resize", closeMenu);
    document.querySelector("main").addEventListener("scroll", closeMenu, { passive: true });
  }

  return { init, visible, showPublic, renderBar, owns, isV2ray, render: () => view.mine && render(), kit: { node, call, ltr, menuButton, closeMenu, readQr } };
})();
