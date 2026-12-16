// Android's choice controls: a segmented picker with a sliding pill for a
// few options, chips for longer lists, and a drop-down (data-dropdown) for
// lists too long for either. Each one mirrors
// a hidden <select>, which stays the source of truth for the rest of the page.
"use strict";

const Choices = (() => {
  const SEGMENTED_MAX = 4;
  const views = new WeakMap();

  function viewFor(select) {
    let view = views.get(select);
    if (!view) {
      view = document.createElement("div");
      view.setAttribute("role", "radiogroup");
      select.after(view);
      select.hidden = true;
      views.set(select, view);
    }
    return view;
  }

  function choose(select, value) {
    if (select.value === value) return;
    select.value = value;
    select.dispatchEvent(new Event("change", { bubbles: true }));
    sync(select);
  }

  function option(select, opt, index) {
    const button = document.createElement("button");
    button.type = "button";
    button.className = "opt";
    button.setAttribute("role", "radio");
    button.style.setProperty("--i", index);
    button.textContent = opt.textContent;
    const active = opt.value === select.value;
    button.classList.toggle("on", active);
    button.setAttribute("aria-checked", String(active));
    button.addEventListener("click", () => choose(select, opt.value));
    return button;
  }

  /**
   * The chosen option on one row; clicked, the others open beneath it, one
   * per row, as the exit-country picker does. For lists too long to sit
   * side by side, such as the languages.
   */
  function dropdown(select, view, options) {
    const open = view.classList.contains("expanded");
    view.className = open ? "dropdown expanded" : "dropdown";
    view.setAttribute("role", "presentation");
    const chosen = options.find((o) => o.value === select.value) || options[0];
    const current = document.createElement("button");
    current.type = "button";
    current.className = "picker-current";
    current.setAttribute("aria-haspopup", "listbox");
    current.setAttribute("aria-expanded", String(open));
    current.innerHTML = `<span class="name"></span><i class="chev" aria-hidden="true"></i>`;
    current.querySelector(".name").textContent = chosen ? chosen.textContent : "";
    current.addEventListener("click", () => {
      view.classList.toggle("expanded");
      sync(select);
    });
    const list = document.createElement("div");
    list.className = "dropdown-list";
    list.setAttribute("role", "listbox");
    list.hidden = !open;
    options.forEach((opt) => {
      const row = document.createElement("button");
      row.type = "button";
      const active = opt.value === select.value;
      row.className = active ? "dropdown-option chosen" : "dropdown-option";
      row.setAttribute("role", "option");
      row.setAttribute("aria-selected", String(active));
      row.innerHTML = `<span class="name"></span>${active ? '<i class="tick" aria-hidden="true"></i>' : ""}`;
      row.querySelector(".name").textContent = opt.textContent;
      row.addEventListener("click", () => {
        view.classList.remove("expanded");
        if (select.value === opt.value) sync(select);
        else choose(select, opt.value);
      });
      list.append(row);
    });
    view.replaceChildren(current, list);
  }

  /** Redraws the control for `select` from its options and value. */
  function sync(select) {
    const view = viewFor(select);
    const options = [...select.options];
    if (select.dataset.dropdown) {
      dropdown(select, view, options);
      return;
    }
    const segmented = options.length <= SEGMENTED_MAX && !select.dataset.chips;
    view.className = segmented ? "segmented" : "chips";
    const index = Math.max(0, options.findIndex((o) => o.value === select.value));
    view.style.setProperty("--n", options.length);
    view.style.setProperty("--i", index);
    // The same pill is kept so it slides to the new choice instead of jumping.
    const kept = view.querySelector(".pill-slide");
    const pill = segmented ? [kept || Object.assign(document.createElement("span"), { className: "pill-slide" })] : [];
    view.replaceChildren(...pill, ...options.map((o, i) => option(select, o, i)));
  }

  function syncAll(root = document) {
    root.querySelectorAll("select").forEach(sync);
  }

  return { sync, syncAll };
})();
