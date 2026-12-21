(() => {
    'use strict';
    const endpoint = '/api/v1/home-assistant';
    const el = id => document.getElementById(id);
    const label = key => t('ha.status.' + key);
    let saved, draft, busy = false, reading = false, stale = false, readVersion = 0;
    const expanded = new Set();

    function reset() {
        draft = new Map(Object.entries(saved.selection));
        el('enabled').checked = saved.enabled;
        el('prefix').value = saved.prefixOverride || '';
        el('prefix').placeholder = saved.configuredPrefix;
        stale = false;
    }
    function draftPrefix() {
        return el('prefix').value || saved.configuredPrefix;
    }
    function previewTopic(item) {
        return draftPrefix() + item.discoveryTopic.slice(saved.prefix.length);
    }
    function changes() {
        const before = saved.enabled ? Object.keys(saved.selection) : [];
        const after = el('enabled').checked ? [...draft.keys()] : [];
        return {
            add: after.filter(id => !before.includes(id)).length,
            remove: before.filter(id => !after.includes(id)).length,
            update: after.filter(id => before.includes(id) && saved.selection[id] !== draft.get(id)).length,
            move: saved.items.filter(item => after.includes(item.id) && item.ownedTopic &&
                item.ownedTopic !== previewTopic(item)).length,
            dirty: el('prefix').value !== (saved.prefixOverride || '') || el('enabled').checked !== saved.enabled || draft.size !== Object.keys(saved.selection).length ||
                [...draft].some(([id, value]) => saved.selection[id] !== value)
        };
    }
    function options(id, values) {
        const select = el(id), prev = select.value;
        select.replaceChildren(new Option(label('all'), ''));
        [...new Set(values.filter(Boolean))].sort().forEach(v => select.add(new Option(v,v)));
        select.value = values.includes(prev) ? prev : '';
    }
    function displayStatus(item) {
        const was = saved.enabled && Object.hasOwn(saved.selection, item.id);
        const will = el('enabled').checked && draft.has(item.id);
        if (was !== will) return will ? 'adding' : 'removing';
        if (will && item.ownedTopic && item.ownedTopic !== previewTopic(item)) return 'moving';
        if (was && saved.selection[item.id] !== draft.get(item.id)) return 'updating';
        return item.status;
    }
    function selectedStatuses() {
        return new Set(Array.from(el('status-filter').querySelectorAll('input:checked'), input => input.value));
    }
    function visible(statuses) {
        const search = el('search').value.toLocaleLowerCase();
        const checkedOnly = el('checked-only').checked;
        return saved.items.filter(i => (!checkedOnly || draft.has(i.id)) &&
            (!statuses.size || statuses.has(displayStatus(i))) &&
            (!el('room').value || el('room').value === i.room) &&
            (!el('type').value || el('type').value === i.type) &&
            (!el('controller').value || el('controller').value === i.action) &&
            i.name.toLocaleLowerCase().includes(search)).sort((a,b) => a.name.localeCompare(b.name));
    }
    function message(id, value) {
        el(id).textContent = value || '';
        el(id).hidden = !value;
    }
    function render() {
        if (!saved) return;
        const enabled = el('enabled').checked;
        el('enabled').disabled = busy || (!!saved.issue && !enabled);
        el('prefix').disabled = busy;
        const invalidPrefix = !/^[^/# +\x00-\x1f\x7f-\x9f]+(?:\/[^/# +\x00-\x1f\x7f-\x9f]+)*$/u.test(draftPrefix());
        el('prefix').setAttribute('aria-invalid', String(invalidPrefix));
        el('prefix-error').hidden = !invalidPrefix;
        el('prefix-help').textContent = t('ha.prefixHelp', {prefix:saved.configuredPrefix, environment:saved.environment});
        const example = saved.items.find(item => draft.has(item.id)) || saved.items[0];
        el('prefix-preview').textContent = invalidPrefix ? '' : example ? previewTopic(example) : draftPrefix() + '/device/…/config';
        el('broker').className = 'badge ' + (saved.brokerConnected ? 'online' : 'offline');
        el('broker').textContent = label(saved.brokerConnected ? 'online' : 'offline');
        el('last-sync').textContent = saved.lastSync ? new Date(saved.lastSync).toLocaleString(document.documentElement.lang) : '—';
        message('issue', saved.issue ? label(saved.issue) : !saved.catalogAvailable ? label('noCatalog') : '');
        message('sync-error', saved.error);
        options('room', saved.items.map(i => i.room));
        options('type', saved.items.map(i => i.type));
        const controllers = new Map(saved.items.filter(i => i.controllerName &&
            (!el('room').value || el('room').value === i.room) &&
            (!el('type').value || el('type').value === i.type)).map(i => [i.action, i.controllerName]));
        const picker = el('controller'), previous = picker.value;
        picker.replaceChildren(new Option(label('all'), ''));
        for (const [id, name] of controllers) picker.add(new Option(name, id));
        picker.value = controllers.has(previous) ? previous : '';
        el('controller-filter').hidden = !controllers.size;
        const statuses = selectedStatuses();
        el('checked-count').textContent = '(' + draft.size + ')';
        el('status-summary').textContent = statuses.size ? [...statuses].map(label).join(', ') : label('all');
        el('clear-status').disabled = !statuses.size;
        const rows = visible(statuses), body = el('items');
        body.replaceChildren();
        for (const i of rows) {
            const row = body.insertRow(), chosen = draft.has(i.id);
            const check = document.createElement('input');
            check.type = 'checkbox';
            check.checked = chosen;
            check.disabled = busy || (!i.platform && !chosen);
            check.setAttribute('aria-label', t('ha.expose') + ' ' + i.name);
            check.onchange = () => { if (check.checked) draft.set(i.id,false); else draft.delete(i.id); render(); };
            row.insertCell().append(check);
            row.insertCell().textContent = i.room || '—';
            const details = document.createElement('details'), summary = document.createElement('summary');
            summary.textContent = i.name;
            details.append(summary);
            details.open = expanded.has(i.id);
            details.ontoggle = () => {
                if (!details.isConnected) return;
                if (details.open) expanded.add(i.id); else expanded.delete(i.id);
            };
            const metadata = document.createElement('dl');
            for (const [key, value, literalName] of [
                ['commands.field.type', i.type], ['commands.field.uuid', i.action || i.id],
                ...(i.entities || []).map(e => {
                    const role = e.key.slice(e.platform.length + 1);
                    const named = role.startsWith('node_') || /^q[1-6]$/.test(role);
                    const key = role === 'value' ? i.type + '.value' : role;
                    return [named ? e.name : 'ha.entity.' + key, e.stateTopic || i.commandTopic, named];
                }),
                ['ha.central.actions', (i.buttons || []).map(cmd => t('ha.central.action.' + cmd)).join(', ')],
                ...(i.windowCounters || []).map(r => ['ha.windowMonitor.' + r.role, r.stateTopic]),
                ['ha.windowMonitor.openings', (i.openings || []).join(', ')],
                ...(i.readings || []).map(r => ['ha.meter.' + r.role, (r.unit ? r.unit + ' · ' : '') + r.stateTopic]),
                ['ha.comfortTopic', i.comfortTopic], ['ha.effectiveTargetTopic', i.effectiveTargetTopic],
                ['ha.operatingModeTopic', i.operatingModeTopic], ['ha.stateTopic', i.stateTopic], ['ha.tiltTopic', i.tiltTopic], ['ha.commandTopic', i.commandTopic],
                ['ha.discoveryTopic', invalidPrefix ? null : previewTopic(i)]
            ]) {
                if (!value) continue;
                const term = document.createElement('dt'), description = document.createElement('dd');
                term.textContent = literalName ? key : t(key); description.textContent = value;
                metadata.append(term, description);
            }
            details.append(metadata);
            if (i.reason) {
                const reason = document.createElement('p');
                reason.className = 'metadata'; reason.textContent = t('ha.reason.' + i.reason);
                details.append(reason);
            }
            row.insertCell().append(details);
            const entity = row.insertCell();
            if (i.entities) {
                entity.textContent = t('ha.entities', {count:i.entities.length});
            } else if (i.buttons) {
                entity.textContent = t('ha.central.buttons', {count:i.buttons.length});
            } else if (i.windowCounters) {
                entity.textContent = t('ha.windowMonitor.sensors', {counters:i.windowCounters.length, openings:i.openings.length});
            } else if (i.readings) {
                entity.textContent = t('ha.meterSensors', {count:i.readings.length});
            } else if (i.minKelvin) {
                entity.textContent = label(i.supportsHs ? 'colorLight' : 'whiteLight') + ' · ' + i.minKelvin + '–' + i.maxKelvin + ' K';
            } else entity.textContent = i.platform ? label(i.type === 'Gate' ? 'gate' : i.platform) + (i.unit ? ' · ' + i.unit : '') : '—';
            if (i.platform === 'binary_sensor' && chosen) {
                const field = document.createElement('label'), box = document.createElement('input');
                box.type = 'checkbox'; box.checked = draft.get(i.id); box.disabled = busy;
                box.onchange = () => { draft.set(i.id,box.checked); render(); };
                field.append(box, label('window')); entity.append(field);
            }
            const badge = document.createElement('span');
            const status = displayStatus(i);
            badge.className = 'badge ' + status; badge.textContent = label(status);
            row.insertCell().append(badge);
        }
        message('empty', rows.length ? '' : label('noMatch'));
        const delta = changes();
        el('changes').textContent = delta.dirty ? [t('ha.summary',delta), delta.move ? t('ha.moves',delta) : ''].filter(Boolean).join(' · ') : '';
        el('cancel').disabled = busy || (!delta.dirty && !stale);
        el('apply').disabled = busy || stale || invalidPrefix || !delta.dirty || (enabled && !!saved.issue);
        el('select-room').disabled = busy || !el('room').value || !rows.some(i => i.platform && !draft.has(i.id));
    }
    async function read() {
        if (reading || busy) return;
        const request = ++readVersion;
        reading = true;
        try {
            const response = await fetch(endpoint, {cache:'no-store'});
            if (!response.ok) throw Error(response.status);
            const next = await response.json();
            if (request !== readVersion || busy) return;
            if (saved && saved.environment !== next.environment) {
                saved = next;
                reset();
                message('feedback','');
                render();
                return;
            }
            if (saved && next.revision < saved.revision) return;
            if (saved && changes().dirty && next.revision !== saved.revision) {
                stale = true;
                message('feedback',label('conflict'));
            } else {
                const keep = saved && changes().dirty;
                saved = next;
                if (!keep) reset();
            }
            render();
        } catch (e) {
            if (request === readVersion) message('feedback', t('ha.requestFailed', {reason:String(e)}));
        } finally {
            if (request === readVersion) reading = false;
        }
    }
    el('apply').onclick = async () => {
        // Ignore an earlier GET even when it finishes after this PUT.
        readVersion++;
        reading = false;
        busy = true; render();
        try {
            const response = await fetch(endpoint, {method:'PUT', headers:{'Content-Type':'application/json'},
                body:JSON.stringify({environment:saved.environment, revision:saved.revision, enabled:el('enabled').checked, prefixOverride:el('prefix').value || null, selection:Object.fromEntries(draft)})});
            const data = await response.json();
            if (!response.ok) {
                stale = response.status === 409;
                throw Error(stale ? label('conflict') : data.error);
            }
            saved = data; reset(); message('feedback',label('saved'));
        } catch (e) { message('feedback',t('ha.requestFailed', {reason:String(e)})); }
        finally { busy = false; render(); }
    };
    el('cancel').onclick = () => {
        reset(); message('feedback',''); render(); read();
    };
    el('select-room').onclick = () => {
        visible(selectedStatuses()).filter(i => i.platform && !draft.has(i.id)).forEach(i => draft.set(i.id,false)); render();
    };
    el('status-filter').addEventListener('change', render);
    el('clear-status').onclick = () => {
        for (const input of el('status-filter').querySelectorAll('input:checked')) input.checked = false;
        render();
        el('status-filter').querySelector('summary').focus();
    };
    ['checked-only','enabled','prefix','room','type','controller','search'].forEach(id => el(id).addEventListener('input',render));
    window.addEventListener('i18n:changed',render);
    read();
    setInterval(() => { if (!document.hidden) read(); }, 5000);
})();
