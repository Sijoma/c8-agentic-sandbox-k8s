// The project site's sidebar and page footer, from one list. Add a page: write its HTML file with
// <body data-page="<file>"> and <aside id="nav"></aside>, then add it here.
const PAGES = [
  { group: "The project" },
  { file: "index.html", title: "Overview" },
  { file: "use-case.html", title: "Use case" },
  { file: "architecture.html", title: "How it works" },
  { file: "credentials.html", title: "Credentials" },
  { file: "findings.html", title: "What we learned" },
  { file: "demo.html", title: "Demo" },
];

(function () {
  const current = document.body.dataset.page;
  const nav = document.getElementById("nav");
  const links = PAGES.map((p) => p.group
    ? `<div class="group">${p.group}</div>`
    : `<a href="${p.file}"${p.file === current ? ' class="current"' : ""}>${p.title}</a>`).join("");
  nav.innerHTML = `<div class="brand">Agent sandboxes for Camunda</div>
    <div class="brand-sub">on Agent Substrate</div>${links}
    <div class="foot">Status 14 December 2026<br>Start: <code>README.md</code></div>`;
  // Previous and next page, in sidebar order.
  const pages = PAGES.filter((p) => p.file);
  const i = pages.findIndex((p) => p.file === current);
  const pager = document.getElementById("pager");
  if (pager && i >= 0) {
    const prev = pages[i - 1], next = pages[i + 1];
    pager.innerHTML = (prev ? `<a href="${prev.file}"><span>Previous</span>${prev.title}</a>` : "<span></span>")
      + (next ? `<a href="${next.file}" style="text-align:right"><span>Next</span>${next.title}</a>` : "");
  }
})();
