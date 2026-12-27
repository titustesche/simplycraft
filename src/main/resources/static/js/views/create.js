import {Api} from "../api.js";
import {busy, clear, confirm, dropzone, h, icon, Popup} from "../ui.js";

const LOADER_LABEL = {vanilla: "Vanilla", fabric: "Fabric", quilt: "Quilt", forge: "Forge", neoforge: "NeoForge", paper: "Paper", purpur: "Purpur", spigot: "Spigot", bukkit: "Bukkit", folia: "Folia"};
const LOADERS = ["vanilla", "fabric", "quilt", "forge", "neoforge", "paper", "purpur", "spigot", "bukkit"];

let lastTab = "create";

export function CreateView({app, main}) {
    let tabs, createPanel, importPanel;
    let disposed = false;
    const field = (label, input, hint) => h("label", {class: "field"}, h("span", null, label), input, hint ? h("span", {class: "small muted"}, hint) : null);

    clear(main,
        h("div", {class: "page-head"}, h("h1", {class: "title"}, "Neuer Server")),
        app.servers.length === 0 ? h("p", {class: "muted"}, "Willkommen! Lege deinen ersten Minecraft-Server an oder importiere einen, den du schon hast.") : null,
        tabs = h("div", {class: "tabs", role: "tablist"}),
        createPanel = createForm(),
        importPanel = importForm());

    function showTab(name) {
        lastTab = name;
        clear(tabs, [["create", "Neu anlegen"], ["import", "Bestehenden importieren"]].map(([key, label]) =>
            h("button", {type: "button", role: "tab", class: "tab" + (name === key ? " active" : ""), "aria-selected": String(name === key),
                onClick: () => showTab(key)}, label)));
        createPanel.classList.toggle("hidden", name !== "create");
        importPanel.classList.toggle("hidden", name !== "import");
        if (name === "create") createPanel.querySelector("input").focus();
    }

    // --- new server ------------------------------------------------------------------------

    function createForm() {
        let form, button;
        form = h("form", {class: "section", onSubmit: submit},
            h("p", {class: "muted small"}, "Die Serverdatei (Version, Link oder eigene .jar) wählst du im nächsten Schritt."),
            h("div", {class: "form-grid"},
                field("Name", h("input", {name: "name", required: true, maxlength: 48, placeholder: "z. B. Survival", autocomplete: "off"})),
                field("Port", h("input", {name: "port", type: "number", min: 1, max: 65535, placeholder: "25565"})),
                field("Xms (Start-RAM)", h("input", {name: "xms", placeholder: app.info.defaultXms ?? "1G"})),
                field("Xmx (Max-RAM)", h("input", {name: "xmx", placeholder: app.info.defaultXmx ?? "4G"}))),
            h("p", {class: "muted small"}, "Der Server bekommt einen eigenen Ordner, z. B. servers/survival/ mit server.jar, mods/ und world/."),
            h("div", {class: "button-row"},
                button = h("button", {type: "submit", class: "pill-button primary"}, icon("plus"), "Server anlegen")));

        async function submit(e) {
            e.preventDefault();
            const data = new FormData(form);
            const value = (key) => (data.get(key) ?? "").toString().trim() || null;
            await busy(button, async () => {
                const view = await Api.post("/api/servers", {
                    name: value("name"),
                    port: value("port") ? Number(value("port")) : null,
                    xms: value("xms"),
                    xmx: value("xmx"),
                });
                await app.loadServers();
                app.go(view.config.id, "settings");
            });
        }

        return form;
    }

    // --- import ----------------------------------------------------------------------------

    function importForm() {
        let progress, progressText, folderHint, folderList, pathInput, review, result;
        let versions = null;

        const panel = h("div", {style: "display: flex; flex-direction: column; gap: 1rem"},
            h("p", {class: "small", style: "margin: 0"},
                "Jeder Ordner im Import-Ordner wird untersucht: Simplycraft rekonstruiert daraus die Einstellungen ",
                "(Loader, Minecraft-Version, Startdatei, Port, EULA – eine vorhandene simplycraft.json hat Vorrang). ",
                "Was fehlt oder nicht stimmt, ergänzt du vor dem Import."),

            h("section", {class: "section", "aria-label": "Import-Ordner"},
                h("div", {class: "split", style: "align-items: center; flex-wrap: wrap"},
                    h("h2", null, "Import-Ordner"),
                    h("button", {type: "button", class: "action-button neutral", onClick: e => busy(e.currentTarget, loadFolders)}, icon("restart", 16), "Neu einlesen")),
                h("p", {class: "muted small", ref: el => folderHint = el}),
                h("div", {class: "row-list", ref: el => folderList = el})),

            h("section", {class: "section", "aria-label": "Archiv hochladen"},
                h("h2", null, "Archiv hochladen"),
                dropzone({
                    title: "Serverordner als .zip oder .tar.gz",
                    hint: "wird in den Import-Ordner entpackt und dann geprüft",
                    accept: ".zip,.tar.gz,.tgz",
                    multiple: false,
                    onFiles: files => uploadArchive(files[0]),
                }),
                h("div", {class: "progress-line hidden", ref: el => progress = el}, h("div")),
                h("p", {class: "muted small hidden", ref: el => progressText = el})),

            h("section", {class: "section", "aria-label": "Anderer Ordner"},
                h("h2", null, "Anderer Ordner auf diesem Rechner"),
                h("form", {class: "command-form", onSubmit: e => { e.preventDefault(); busy(e.submitter, () => openPath(pathInput.value.trim())); }},
                    h("label", {class: "field-pill compact"},
                        icon("server", 16),
                        pathInput = h("input", {placeholder: "/pfad/zum/server", "aria-label": "Pfad des Serverordners", autocomplete: "off", required: true})),
                    h("button", {type: "submit", class: "pill-button", "aria-label": "Prüfen"}, icon("search"), h("span", {class: "label"}, "Prüfen"))),
                h("p", {class: "muted small"}, "Der Ordner wird kopiert, das Original bleibt unverändert.")),

            review = h("section", {class: "section import-review hidden", "aria-label": "Import prüfen"}),
            result = h("section", {class: "section import-result hidden", "aria-live": "polite"}));

        loadFolders();

        // --- folder list -----------------------------------------------------------------

        async function loadFolders() {
            try {
                const data = await Api.get("/api/import/folders");
                if (disposed) return;
                clear(folderHint, "Ordner in ", h("code", null, data.path),
                    data.folders.length ? "" : " – noch leer. Lege Serverordner hinein (unter Docker: ./data/import) oder lade ein Archiv hoch.");
                clear(folderList, data.folders.map(folderRow));
            } catch (e) {
                clear(folderHint, h("span", {class: "danger-text"}, `Import-Ordner nicht lesbar: ${e.message}`));
            }
        }

        function folderRow(preview) {
            const p = preview.proposal;
            let meta, badge;
            if (!preview.looksLikeServer) {
                meta = "kein Minecraft-Server erkannt";
                badge = null;
            } else {
                const parts = [p.loader ? (LOADER_LABEL[p.loader] ?? p.loader) : "Loader ?", p.gameVersion ?? "Version ?"];
                if (preview.detection.mods) parts.push(`${preview.detection.mods} Mods`);
                parts.push(`Port ${p.port ?? "25565"}`);
                if (preview.hasConfig) parts.push("simplycraft.json");
                meta = parts.join(" · ");
                const open = preview.missing.length;
                badge = h("span", {class: "badge " + (open ? "warn-text" : "accent-text")}, open ? `${open} ${open === 1 ? "Angabe fehlt" : "Angaben fehlen"}` : "vollständig");
            }
            return h("div", {class: "row" + (preview.looksLikeServer ? "" : " inactive")},
                h("div", {class: "avatar"}, icon("server", 16)),
                h("div", {style: "min-width: 0"},
                    h("p", {class: "row-title"}, preview.folder, " ", badge),
                    h("p", {class: "row-meta"}, meta)),
                h("div", {class: "row-actions"},
                    preview.looksLikeServer
                        ? h("button", {type: "button", class: "action-button tertiary", onClick: () => showReview(preview, false)}, icon("check", 16), "Prüfen & importieren")
                        : null));
        }

        async function uploadArchive(file) {
            const lower = file.name.toLowerCase();
            if (![".zip", ".tar.gz", ".tgz"].some(ext => lower.endsWith(ext))) {
                return Popup.warn("Nicht unterstützt", "Nur .zip- und .tar.gz-Archive können importiert werden");
            }
            const form = new FormData();
            form.append("file", file);
            progress.classList.remove("hidden");
            progressText.classList.remove("hidden");
            progressText.textContent = "Wird hochgeladen …";
            try {
                const preview = await Api.upload("/api/import/archive", form, p => {
                    progress.firstElementChild.style.width = `${Math.round(p * 100)}%`;
                    if (p >= 1) progressText.textContent = "Wird entpackt und untersucht …";
                });
                await loadFolders();
                if (!preview.looksLikeServer) {
                    Popup.warn("Kein Server erkannt", `Das Archiv wurde nach ${preview.path} entpackt, enthält aber keinen Minecraft-Server.`);
                } else {
                    showReview(preview, true);
                }
            } catch (e) {
                Popup.error("Archiv konnte nicht entpackt werden", e.message);
            } finally {
                progress.classList.add("hidden");
                progressText.classList.add("hidden");
                progress.firstElementChild.style.width = "0";
            }
        }

        async function openPath(path) {
            if (!path) return;
            const preview = await Api.get(`/api/import/preview?path=${encodeURIComponent(path)}`);
            if (!preview.looksLikeServer) return Popup.warn("Kein Server erkannt", preview.warnings[0] ?? path);
            showReview(preview, false);
        }

        // --- review ------------------------------------------------------------------------

        function showReview(preview, fromArchive) {
            const p = preview.proposal;
            const d = preview.detection;
            const missing = new Set(preview.missing);
            const sources = d.sources ?? {};
            const fields = {};

            const hint = (key, detected) => {
                if (missing.has(key)) return h("span", {class: "small warn-text"}, "nicht erkannt – bitte angeben");
                if (preview.hasConfig && !sources[key]) return h("span", {class: "small muted"}, "aus simplycraft.json");
                return sources[key] ? h("span", {class: "small muted"}, `erkannt: ${sources[key]}`) : (detected ? null : h("span", {class: "small muted"}, "Standard"));
            };
            const reviewField = (key, label, input, extraHint) => h("label", {class: "field" + (missing.has(key) ? " missing" : "")},
                h("span", null, label), fields[key] = input, hint(key, !["port", "xms", "xmx"].includes(key)), extraHint ?? null);

            const loaders = [...LOADERS];
            if (p.loader && !loaders.includes(p.loader)) loaders.push(p.loader);
            const candidates = d.launchCandidates ?? [];
            const launch = preview.launchFile;
            if (launch && !candidates.includes(launch)) candidates.unshift(launch);

            let commandHint, eula, removeSource, button;
            clear(review,
                h("div", {class: "split", style: "align-items: center; flex-wrap: wrap"},
                    h("h2", null, `„${preview.folder}“ importieren`),
                    h("button", {type: "button", class: "icon-button", "aria-label": "Schließen", title: "Schließen", onClick: () => review.classList.add("hidden")}, icon("close", 16))),
                h("p", {class: "small muted", style: "overflow-wrap: anywhere"}, preview.path),
                preview.hasConfig ? h("p", {class: "small"}, "Der Ordner enthält eine simplycraft.json – ihre Einstellungen werden übernommen.") : null,

                h("div", {class: "form-grid"},
                    h("label", {class: "field"}, h("span", null, "Name"),
                        fields.name = h("input", {maxlength: 48, value: p.name ?? preview.folder, autocomplete: "off", required: true})),
                    reviewField("loader", "Loader", h("select", null,
                        h("option", {value: "", selected: !p.loader}, "– bitte wählen –"),
                        loaders.map(l => h("option", {value: l, selected: l === p.loader}, LOADER_LABEL[l] ?? l)))),
                    reviewField("gameVersion", "Minecraft-Version", h("input", {value: p.gameVersion ?? "", placeholder: "z. B. 1.21.1", list: "import-versions", autocomplete: "off",
                        onFocus: loadVersions})),
                    reviewField("port", "Port", h("input", {type: "number", min: 1, max: 65535, value: p.port ?? "", placeholder: "25565"})),
                    reviewField("xms", "Xms (Start-RAM)", h("input", {value: p.xms ?? "", placeholder: app.info.defaultXms ?? "1G"})),
                    reviewField("xmx", "Xmx (Max-RAM)", h("input", {value: p.xmx ?? "", placeholder: app.info.defaultXmx ?? "4G"}))),
                h("datalist", {id: "import-versions"}),

                reviewField("launchFile", "Startdatei", h("select", {onChange: () => renderCommand()},
                        h("option", {value: "", selected: !launch}, "keine – später in den Einstellungen wählen"),
                        candidates.map(c => h("option", {value: c, selected: c === launch}, c))),
                    commandHint = h("span", {class: "small muted", style: "overflow-wrap: anywhere"})),

                h("label", {class: "check" + (missing.has("eulaAccepted") ? " missing" : "")},
                    eula = h("input", {type: "checkbox", checked: p.eulaAccepted}),
                    h("span", null, "Ich akzeptiere die ",
                        h("a", {href: "https://aka.ms/MinecraftEULA", target: "_blank", rel: "noopener"}, "Minecraft-EULA"),
                        sources.eulaAccepted ? h("span", {class: "muted small"}, " (bereits in eula.txt akzeptiert)") : null)),
                preview.inImportFolder ? h("label", {class: "check"},
                    removeSource = h("input", {type: "checkbox", checked: fromArchive}),
                    h("span", null, "Verschieben statt kopieren", h("span", {class: "muted small"}, " – der Ordner verschwindet aus dem Import-Ordner"))) : null,

                preview.warnings.length ? h("ul", {class: "warn-text small", style: "margin: 0; padding-left: 1.2rem"}, preview.warnings.map(w => h("li", null, w))) : null,
                h("div", {class: "button-row"},
                    button = h("button", {type: "button", class: "pill-button primary", onClick: () => submit()}, icon("download"), "Importieren"),
                    h("button", {type: "button", class: "pill-button", onClick: () => review.classList.add("hidden")}, "Abbrechen")));

            function renderCommand() {
                const selected = fields.launchFile.value;
                if (!selected) commandHint.textContent = "Ohne Startdatei kann der Server nicht starten.";
                else if (selected === launch && p.customCommand) commandHint.textContent = `Startbefehl: ${p.customCommand}`;
                else if (selected === "server.jar") commandHint.textContent = "Startet mit dem Standardbefehl.";
                else commandHint.textContent = "Der passende Startbefehl wird beim Import eingetragen.";
            }

            async function submit() {
                const value = key => fields[key].value.trim();
                const open = [];
                if (!value("loader")) open.push("Loader");
                if (!value("gameVersion")) open.push("Minecraft-Version");
                if (!value("launchFile")) open.push("Startdatei");
                if (!eula.checked) open.push("EULA");
                if (open.length && !await confirm("Angaben fehlen",
                    `${open.join(", ")} ${open.length === 1 ? "fehlt" : "fehlen"} noch. Du kannst das später in den Einstellungen ergänzen. Trotzdem importieren?`, "Importieren")) return;

                await busy(button, async () => {
                    button.replaceChildren(h("span", {class: "spinner"}), removeSource?.checked ? "Verschiebe …" : "Kopiere …");
                    try {
                        const data = await Api.post("/api/import/folder", {
                            path: preview.path,
                            name: value("name") || null,
                            loader: value("loader"),
                            gameVersion: value("gameVersion"),
                            launchFile: value("launchFile"),
                            port: value("port") ? Number(value("port")) : null,
                            xms: value("xms") || null,
                            xmx: value("xmx") || null,
                            eulaAccepted: eula.checked,
                            removeSource: removeSource?.checked ?? false,
                        });
                        review.classList.add("hidden");
                        await done(data);
                    } finally {
                        button.replaceChildren(icon("download"), "Importieren");
                    }
                });
            }

            renderCommand();
            result.classList.add("hidden");
            review.classList.remove("hidden");
            review.scrollIntoView({behavior: "smooth", block: "start"});
            (review.querySelector(".field.missing input, .field.missing select") ?? fields.name).focus({preventScroll: true});
        }

        async function loadVersions() {
            if (versions) return;
            versions = [];
            try {
                versions = await Api.get("/api/versions?type=VANILLA&snapshots=false");
                const list = document.getElementById("import-versions");
                if (list) clear(list, versions.map(v => h("option", {value: v.id})));
            } catch { /* free text still works */ }
        }

        async function done(data) {
            await app.loadServers();
            if (disposed) return;
            const config = data.server.config;
            const d = data.detection;
            const row = (label, value) => [h("dt", null, label), h("dd", null, value ?? "–")];
            const go = (view, label, primary) => h("button", {type: "button", class: "pill-button" + (primary ? " primary" : ""), onClick: () => app.go(config.id, view)}, label);

            clear(result,
                h("h2", null, `„${config.name}“ importiert`),
                h("dl", null,
                    row("Ordner", h("code", null, `servers/${config.id}/`)),
                    row("Loader", config.loader ? (LOADER_LABEL[config.loader] ?? config.loader) : "–"),
                    row("Minecraft", config.gameVersion ?? "–"),
                    row("Startdatei", config.jar ? h("code", null, config.jar.source === "IMPORT" ? config.jar.origin : "server.jar") : "keine"),
                    config.customCommand ? row("Startbefehl", h("code", null, config.customCommand)) : null,
                    row("Port", String(config.port ?? "25565 (Standard)")),
                    row("Mods", d.mods === 0 ? "keine" : `${d.mods} · ${data.recognisedMods} auf Modrinth erkannt`),
                    row("EULA", config.eulaAccepted ? "akzeptiert" : "noch nicht akzeptiert")),
                data.notes.length ? h("ul", {class: "warn-text"}, data.notes.map(n => h("li", null, n))) : null,
                h("div", {class: "button-row"},
                    go("console", "Zur Konsole", true),
                    d.mods > 0 ? go("mods", "Mods ansehen") : null,
                    go("settings", "Einstellungen")));
            result.classList.remove("hidden");
            result.scrollIntoView({behavior: "smooth", block: "nearest"});
            Popup.info("Importiert", config.name);
            loadFolders();
        }

        return panel;
    }

    showTab(lastTab);
    return () => { disposed = true; };
}
