import {Api, enc} from "../api.js";
import {actionButton, busy, clear, confirm, dropzone, Format, h, icon, iconButton, isRunning, Popup} from "../ui.js";

const LOADER_LABEL = {fabric: "Fabric", quilt: "Quilt", forge: "Forge", neoforge: "NeoForge"};

// Stays selected when switching between servers or views
let lastTab = "installed";

export function ModsView({app, main}) {
    const id = app.current.config.id;
    const base = `/api/servers/${enc(id)}`;
    const config = app.current.config;
    const hasLoader = config.loader && config.loader !== "vanilla";
    let mods = [];
    let installed = new Set();
    /** Updates by Modrinth project id */
    let updates = new Map();
    let unknown = new Set();
    let check = null, checking = false, checkError = null;
    let filter = "";
    let disposed = false;
    let searched = false;

    let count, tabs, installedPanel, browsePanel, list, checkInfo, toolbarButtons, uploadProgress;
    let results, searchInput, resultInfo, moreButton;
    let query = "", offset = 0;

    clear(main,
        h("div", {class: "page-head"},
            h("div", {class: "page-head-title"},
                h("h1", {class: "title"}, "Mods"),
                h("p", {class: "muted small", ref: el => count = el})),
            h("p", {class: "muted small", style: "margin: 0"},
                hasLoader ? `Loader ${config.loader}${config.gameVersion ? " · Minecraft " + config.gameVersion : ""}` : "Kein Mod-Loader")),
        restartHint(),
        tabs = h("div", {class: "tabs", role: "tablist"}),

        installedPanel = h("div", {class: "mods-panel"},
            h("div", {class: "toolbar"},
                h("label", {class: "field-pill compact toolbar-filter"},
                    icon("search", 16),
                    h("input", {type: "search", placeholder: "Installierte Mods filtern", "aria-label": "Installierte Mods filtern",
                        onInput: e => { filter = e.target.value.trim().toLowerCase(); renderList(); }})),
                toolbarButtons = h("div", {class: "button-row"})),
            h("p", {class: "muted small", style: "margin: 0", ref: el => checkInfo = el}),
            h("div", {class: "row-list", ref: el => list = el}),
            dropzone({
                title: "Mods hierher ziehen",
                hint: "oder klicken · .jar-Dateien landen im mods-Ordner und werden auf Modrinth erkannt",
                accept: ".jar",
                multiple: true,
                onFiles: upload,
            }),
            h("div", {class: "progress-line hidden", ref: el => uploadProgress = el}, h("div"))),

        browsePanel = h("section", {class: "mods-panel", "aria-label": "Modrinth"},
            h("div", {class: "split", style: "align-items: center; flex-wrap: wrap"},
                h("p", {class: "muted small", style: "margin: 0"}, "Mods passend zu Loader und Minecraft-Version des Servers, inklusive benötigter Abhängigkeiten."),
                h("a", {class: "muted small", href: "https://modrinth.com/mods", target: "_blank", rel: "noopener"}, "modrinth.com")),
            hasLoader ? null : h("p", {class: "warn-text small"},
                "Dieser Server hat keinen Mod-Loader. Installiere unter Einstellungen eine Fabric-Version oder trage den Loader ein (z. B. bei Forge/NeoForge per Link)."),
            h("form", {class: "command-form", onSubmit: e => { e.preventDefault(); search(searchInput.value.trim(), 0); }},
                h("label", {class: "field-pill compact"},
                    icon("search", 16),
                    h("input", {type: "search", placeholder: "Mods auf Modrinth suchen, z. B. lithium", "aria-label": "Modrinth durchsuchen", ref: el => searchInput = el})),
                h("button", {type: "submit", class: "pill-button", "aria-label": "Suchen"}, icon("search"), h("span", {class: "label"}, "Suchen"))),
            h("p", {class: "muted small", ref: el => resultInfo = el}),
            h("div", {class: "row-list", ref: el => results = el}),
            moreButton = h("button", {type: "button", class: "pill-button hidden", onClick: e => busy(e.currentTarget, () => search(query, offset + 20, true))}, "Mehr laden"))
    );

    function restartHint() {
        return isRunning(app.status?.state)
            ? h("p", {class: "warn-text small", style: "margin: 0"}, "Änderungen an Mods werden erst nach einem Neustart des Servers aktiv.")
            : null;
    }

    // --- tabs --------------------------------------------------------------------------------

    function showTab(name) {
        lastTab = name;
        renderTabs();
        installedPanel.classList.toggle("hidden", name !== "installed");
        browsePanel.classList.toggle("hidden", name !== "browse");
        if (name === "browse" && !searched && hasLoader) search("", 0);
        if (name === "browse") searchInput.focus();
    }

    function renderTabs() {
        const label = updates.size > 0 ? `Installiert (${mods.length}) · ${updates.size} ${updates.size === 1 ? "Update" : "Updates"}` : `Installiert (${mods.length})`;
        clear(tabs, [["installed", label], ["browse", "Modrinth durchsuchen"]].map(([key, text]) =>
            h("button", {type: "button", role: "tab", class: "tab" + (lastTab === key ? " active" : ""), "aria-selected": String(lastTab === key),
                onClick: () => showTab(key)}, text)));
    }

    // --- installed mods ------------------------------------------------------------------------

    /** Lists the mods, then asks Modrinth about them (cached on the server unless force) */
    async function load(force = false) {
        try {
            mods = await Api.get(`${base}/mods`);
            if (disposed) return;
            render();
        } catch (e) {
            Popup.error("Mods konnten nicht geladen werden", e.message);
        }
        await checkUpdates(force);
    }

    async function checkUpdates(force) {
        if (mods.length === 0 && !force) {
            check = null;
            updates = new Map();
            return render();
        }
        checking = true;
        renderCheck();
        try {
            const result = await Api.get(`${base}/modrinth/updates${force ? "?refresh=true" : ""}`);
            if (disposed) return;
            check = result;
            checkError = null;
            mods = result.mods;
            unknown = new Set(result.unknown);
            updates = new Map();
            for (const update of result.updates) {
                const mod = mods.find(m => m.fileName === update.fileName);
                updates.set(mod?.modrinth?.projectId ?? update.projectId, update);
            }
            if (result.detected > 0) {
                Popup.info("Mods erkannt", `${result.detected} ${result.detected === 1 ? "Mod wurde" : "Mods wurden"} auf Modrinth gefunden`);
            }
        } catch (e) {
            checkError = e.message;
        } finally {
            checking = false;
            if (!disposed) render();
        }
    }

    function render() {
        installed = new Set(mods.map(m => m.modrinth?.projectId).filter(Boolean));
        const active = mods.filter(m => m.enabled).length;
        count.textContent = `${mods.length} installiert · ${active} aktiv`;
        renderTabs();
        renderCheck();
        renderList();
        for (const row of results.querySelectorAll("[data-project]")) markInstalled(row);
    }

    function renderCheck() {
        let text;
        if (checking) text = [h("span", {class: "spinner"}), " Suche nach Updates …"];
        else if (checkError) text = h("span", {class: "danger-text"}, `Update-Suche fehlgeschlagen: ${checkError}`);
        else if (check?.note) text = h("span", {class: "warn-text"}, check.note);
        else if (check) {
            const time = new Date(check.checkedAt).toLocaleTimeString("de-DE", {hour: "2-digit", minute: "2-digit"});
            const status = updates.size === 0 ? "Alle Mods sind aktuell" : `${updates.size} ${updates.size === 1 ? "Update" : "Updates"} verfügbar`;
            const notFound = unknown.size > 0 ? ` · ${unknown.size} nicht auf Modrinth` : "";
            text = `${status}${notFound} · geprüft um ${time}`;
        }
        clear(checkInfo, text);

        clear(toolbarButtons,
            h("button", {type: "button", class: "pill-button", disabled: checking || mods.length === 0, title: "Erneut bei Modrinth nachsehen", "aria-label": "Nach Updates suchen",
                onClick: e => busy(e.currentTarget, () => checkUpdates(true))},
                icon("restart", 16), h("span", {class: "label"}, "Nach Updates suchen")),
            updates.size > 0 ? h("button", {type: "button", class: "pill-button primary", disabled: checking,
                onClick: e => updateAll(e.currentTarget)},
                icon("download", 16), h("span", {class: "label"}, `Alle aktualisieren (${updates.size})`)) : null);
    }

    function renderList() {
        const shown = mods.filter(m => !filter || [title(m), m.fileName].some(t => t.toLowerCase().includes(filter)));
        if (mods.length === 0) {
            clear(list, h("p", {class: "empty-text"}, "Noch keine Mods installiert. Lade .jar-Dateien hoch oder suche auf Modrinth."));
        } else if (shown.length === 0) {
            clear(list, h("p", {class: "empty-text"}, "Kein Mod passt zum Filter"));
        } else {
            // Mods with an update first, otherwise by name (as the server sorts them)
            const withUpdate = shown.filter(m => updateOf(m));
            clear(list, [...withUpdate, ...shown.filter(m => !updateOf(m))].map(modRow));
        }
    }

    function updateOf(mod) {
        return mod.modrinth ? updates.get(mod.modrinth.projectId) : null;
    }

    function title(mod) {
        return mod.modrinth?.title ?? mod.metadata?.name ?? mod.name;
    }

    function modRow(mod) {
        const source = mod.modrinth;
        const update = updateOf(mod);
        const version = source?.versionNumber ?? mod.metadata?.version;
        const meta = [];
        if (version) meta.push(version);
        meta.push(Format.bytes(mod.size));
        if (source) meta.push("Modrinth");
        else if (unknown.has(mod.fileName) && check) meta.push("nicht auf Modrinth");
        else meta.push("hochgeladen");
        if (!mod.enabled) meta.push("deaktiviert");

        const modLoader = mod.metadata?.loader;
        const wrongLoader = hasLoader && modLoader && modLoader !== config.loader && !(config.loader === "quilt" && modLoader === "fabric");
        let updateButton;

        return h("div", {class: "row mod-row" + (mod.enabled ? "" : " disabled")},
            avatar(source?.iconUrl, title(mod)),
            h("div", {style: "min-width: 0"},
                h("p", {class: "row-title", title: mod.fileName}, title(mod)),
                h("p", {class: "row-meta", title: mod.fileName}, meta.join(" · ")),
                update ? h("p", {class: "row-update"}, `Update: ${update.currentVersion ?? version ?? "?"} → ${update.versionNumber}`,
                    update.versionType !== "release" ? ` (${update.versionType})` : "") : null,
                wrongLoader ? h("p", {class: "row-meta warn-text"}, `Für ${LOADER_LABEL[modLoader] ?? modLoader} gebaut, der Server nutzt ${LOADER_LABEL[config.loader] ?? config.loader}`) : null),
            h("div", {class: "row-actions"},
                update ? updateButton = actionButton("download", "Aktualisieren", () => updateMod(mod, update, updateButton), {class: "tertiary"}) : null,
                h("label", {class: "switch", title: mod.enabled ? "Aktiv – klicken zum Deaktivieren" : "Inaktiv – klicken zum Aktivieren"},
                    h("input", {type: "checkbox", role: "switch", checked: mod.enabled, "aria-label": `${title(mod)} aktiv`,
                        onChange: e => busy(e.currentTarget, async () => {
                            try {
                                await Api.patch(`${base}/mods/${enc(mod.fileName)}`, {enabled: e.target.checked});
                            } finally {
                                await load();
                            }
                        })}),
                    h("span", {"aria-hidden": "true"})),
                source ? h("a", {class: "icon-button", href: `https://modrinth.com/mod/${enc(source.slug ?? source.projectId)}`, target: "_blank", rel: "noopener", title: "Auf Modrinth öffnen", "aria-label": "Auf Modrinth öffnen"}, icon("external", 16)) : null,
                iconButton("trash", "Mod entfernen", async e => {
                    if (!await confirm("Mod entfernen", `${title(mod)} (${mod.fileName}) wird aus dem mods-Ordner gelöscht.`, "Entfernen")) return;
                    await busy(e.currentTarget, async () => {
                        await Api.del(`${base}/mods/${enc(mod.fileName)}`);
                        Popup.info("Entfernt", title(mod));
                        await load();
                    });
                }, {class: "danger"})));
    }

    async function updateMod(mod, update, button) {
        await busy(button, async () => {
            button.replaceChildren(h("span", {class: "spinner"}), "Aktualisiere …");
            try {
                await Api.post(`${base}/modrinth/install`, {projectId: update.projectId, versionId: update.versionId});
                Popup.info("Aktualisiert", `${title(mod)} ${update.versionNumber}`);
            } finally {
                await load();
            }
        });
    }

    async function updateAll(button) {
        const todo = [...updates.values()];
        const failed = [];
        button.disabled = true;
        for (const [i, update] of todo.entries()) {
            button.replaceChildren(h("span", {class: "spinner"}), `Aktualisiere ${i + 1}/${todo.length} …`);
            try {
                await Api.post(`${base}/modrinth/install`, {projectId: update.projectId, versionId: update.versionId});
            } catch (e) {
                const mod = mods.find(m => m.fileName === update.fileName);
                failed.push(`${mod ? title(mod) : update.fileName}: ${e.message}`);
            }
            if (disposed) return;
        }
        if (failed.length) Popup.error(`${failed.length} von ${todo.length} Updates fehlgeschlagen`, failed.join(" · "), 10);
        else Popup.info("Aktualisiert", `${todo.length} ${todo.length === 1 ? "Mod" : "Mods"} auf dem neuesten Stand`);
        await load();
    }

    async function upload(files) {
        const jars = files.filter(f => f.name.toLowerCase().endsWith(".jar"));
        if (jars.length !== files.length) Popup.warn("Übersprungen", "Nur .jar-Dateien können als Mod hochgeladen werden");
        if (jars.length === 0) return;
        const form = new FormData();
        jars.forEach(f => form.append("files", f));
        uploadProgress.classList.remove("hidden");
        try {
            await Api.upload(`${base}/mods`, form, p => uploadProgress.firstElementChild.style.width = `${Math.round(p * 100)}%`);
            Popup.info("Hochgeladen", `${jars.length} ${jars.length === 1 ? "Mod" : "Mods"} hinzugefügt`);
            await load();
        } catch (e) {
            Popup.error("Upload fehlgeschlagen", e.message);
        } finally {
            uploadProgress.classList.add("hidden");
            uploadProgress.firstElementChild.style.width = "0";
        }
    }

    // --- Modrinth ----------------------------------------------------------------------------

    async function search(q, from, more = false) {
        searched = true;
        query = q;
        offset = from;
        if (!more) clear(results, h("div", {class: "button-row muted small"}, h("span", {class: "spinner"}), "Suche läuft …"));
        try {
            const result = await Api.get(`${base}/modrinth/search?query=${enc(q)}&offset=${from}&limit=20`);
            if (disposed) return;
            if (!more) clear(results);
            if (result.hits.length === 0 && !more) results.appendChild(h("p", {class: "empty-text"}, "Keine passenden Mods gefunden"));
            result.hits.forEach(hit => results.appendChild(hitRow(hit)));
            const shown = from + result.hits.length;
            resultInfo.textContent = `${Format.count(result.total_hits)} Treffer` + (hasLoader ? ` für ${config.loader}${config.gameVersion ? " " + config.gameVersion : ""}` : "");
            moreButton.classList.toggle("hidden", shown >= result.total_hits);
        } catch (e) {
            clear(results, h("p", {class: "danger-text small"}, `Modrinth nicht erreichbar: ${e.message}`));
        }
    }

    function hitRow(hit) {
        const row = h("div", {class: "row", "data-project": hit.project_id},
            avatar(hit.icon_url, hit.title, true),
            h("div", {style: "min-width: 0"},
                h("p", {class: "row-title"}, hit.title, h("span", {class: "muted small"}, ` von ${hit.author}`)),
                h("p", {class: "row-description"}, hit.description),
                h("p", {class: "row-meta"}, `${Format.count(hit.downloads)} Downloads · ${(hit.categories ?? []).slice(0, 4).join(", ")}`)),
            h("div", {class: "row-actions"}));
        markInstalled(row);
        return row;
    }

    /** Install, update (only when Modrinth has a newer version) or nothing to do */
    function markInstalled(row) {
        const project = row.dataset.project;
        const actions = row.querySelector(".row-actions");
        if (actions.querySelector("button[data-busy]")) return;
        let button;
        if (!installed.has(project)) {
            button = actionButton("download", "Installieren", () => install(project, null, button, "Installiert"), {class: "tertiary", disabled: !hasLoader});
        } else if (updates.has(project)) {
            const update = updates.get(project);
            button = actionButton("download", `Aktualisieren auf ${update.versionNumber}`, () => install(project, update.versionId, button, "Aktualisiert"), {class: "tertiary"});
        } else {
            button = actionButton("check", "Installiert", null, {class: "neutral", disabled: true});
            button.title = "Bereits installiert und aktuell – verwalten unter „Installiert“";
        }
        clear(actions, button);
    }

    async function install(projectId, versionId, button, done) {
        button.dataset.busy = "true";
        await busy(button, async () => {
            button.replaceChildren(h("span", {class: "spinner"}), versionId ? "Aktualisiere …" : "Installiere …");
            try {
                const result = await Api.post(`${base}/modrinth/install`, {projectId, versionId});
                const names = result.installed.map(m => m.modrinth?.title ?? m.name);
                const deps = names.length > 1 ? ` (inkl. ${names.slice(1).join(", ")})` : "";
                Popup.info(done, `${names[0] ?? projectId}${deps}`);
            } finally {
                delete button.dataset.busy;
                await load();
            }
        });
    }

    function avatar(url, name, large = false) {
        return h("div", {class: "avatar" + (large ? " large" : "")},
            url ? h("img", {src: url, alt: "", loading: "lazy", referrerpolicy: "no-referrer"}) : (name ?? "?").charAt(0).toUpperCase());
    }

    showTab(lastTab);
    load();
    return () => { disposed = true; };
}
