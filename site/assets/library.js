const filter = document.querySelector(".library-filter");
const input = document.querySelector("#doc-search");
const count = document.querySelector("#doc-count");
const empty = document.querySelector("#doc-empty");
const groups = [...document.querySelectorAll(".library-group")].map((section) => ({
  section,
  entries: [...section.querySelectorAll("[data-doc-search]")].map((entry) => ({
    entry,
    text: entry.dataset.docSearch.toLocaleLowerCase(),
  })),
}));

function search() {
  const terms = input.value.toLocaleLowerCase().trim().split(/\s+/).filter(Boolean);
  let matches = 0;
  for (const { section, entries } of groups) {
    let visible = 0;
    for (const { entry, text } of entries) {
      entry.hidden = !terms.every((term) => text.includes(term));
      if (!entry.hidden) visible++;
    }
    section.hidden = visible === 0;
    matches += visible;
  }
  count.textContent = `${matches} ${matches === 1 ? "document" : "documents"}`;
  empty.hidden = matches !== 0;
}

if (filter && input && count && empty) {
  filter.hidden = false;
  input.addEventListener("input", search);
  search();
}
