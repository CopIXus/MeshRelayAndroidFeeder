const VIEW_KEY = 'mrsf_view';
let cfg = null;
let timer = null;
let dirty = false;
let suppressDirty = false;
let confirmAction = null;

function setDirty(on) {
  dirty = on;
  const bar = $('savebar');
  if (bar) bar.classList.toggle('hide', !on);
}

function fieldValue(el) {
  if (!el) return '';
  if (el.type === 'checkbox') return el.checked ? '1' : '0';
  return el.value;
}

function isToggleField(el) {
  return el && (el.tagName === 'SELECT' || (el.tagName === 'INPUT' && (el.type === 'checkbox' || el.type === 'radio')));
}

function markFieldBaseline(root) {
  (root || document).querySelectorAll('#viewSetup input, #viewSetup select, #viewSetup textarea').forEach((el) => {
    if (el.type === 'file' || el.type === 'button') return;
    el.dataset.saved = fieldValue(el);
    el.classList.remove('field-dirty');
  });
}

function paintField(el) {
  if (!el || el.dataset.saved == null) return;
  const changed = fieldValue(el) !== el.dataset.saved;
  el.classList.toggle('field-dirty', changed);
  if (changed) el.classList.remove('field-saved');
}

function flashSaved(el) {
  if (!el) return;
  el.classList.remove('field-dirty');
  el.classList.add('field-saved');
  setTimeout(() => el.classList.remove('field-saved'), 900);
}

function showSaveState(msg, ok) {
  const el = $('saveState');
  if (!el) return;
  el.textContent = msg || '';
  el.style.color = ok ? 'var(--ok)' : (msg ? 'var(--bad)' : '');
}

let saveChain = Promise.resolve();

function queueSave(flashEl) {
  saveChain = saveChain.then(() => saveSetup(flashEl)).catch((e) => {
    showSaveState(e && e.message ? e.message : 'Save failed', false);
  });
  return saveChain;
}

async function saveSetup(flashEl) {
  const body = collectConfig();
  const source = location.hostname === '127.0.0.1' || location.hostname === 'localhost' ? 'phone' : 'web';
  await api('/api/config', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-Config-Source': source },
    body: JSON.stringify(body),
  });
  cfg = body;
  markFieldBaseline();
  flashSaved(flashEl);
  if ($('htitle')) $('htitle').textContent = body.ui_title || 'Mesh Relay Feeder';
  setDirty(false);
  showSaveState('Saved', true);
}

function askConfirm(title, body, action) {
  confirmAction = action;
  $('confirmTitle').textContent = title;
  $('confirmBody').textContent = body;
  $('confirmModal').classList.remove('hide');
}

function closeConfirm() {
  confirmAction = null;
  $('confirmModal').classList.add('hide');
}

const $ = (id) => document.getElementById(id);
const esc = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));

async function api(path, opts = {}) {
  const r = await fetch(path, opts);
  if (r.status === 401) { location.href = '/'; throw new Error('auth'); }
  if (!r.ok) throw new Error(await r.text());
  const ct = r.headers.get('content-type') || '';
  return ct.includes('json') ? r.json() : r.text();
}

function setView(v) {
  if (v !== 'live' && v !== 'dashboard' && v !== 'setup' && v !== 'about') v = 'live';
  $('viewLive').classList.toggle('hide', v !== 'live');
  if ($('viewDashboard')) $('viewDashboard').classList.toggle('hide', v !== 'dashboard');
  $('viewSetup').classList.toggle('hide', v !== 'setup');
  $('viewAbout').classList.toggle('hide', v !== 'about');
  document.querySelectorAll('[data-nav]').forEach((b) => b.classList.toggle('active', b.dataset.nav === v));
  localStorage.setItem(VIEW_KEY, v);
  if (location.hash.replace(/^#/, '') !== v) {
    try { history.replaceState(null, '', '#' + v); } catch (_) {}
  }
  if (v === 'about') fillAbout();
  const content = $('content');
  if (content) content.scrollTop = 0;
}
window.setView = setView;

function fillAbout() {
  const el = $('aboutVer');
  if (!el) return;
  const ver = ($('hver') && $('hver').textContent) || '';
  el.textContent = ver ? ('v' + String(ver).replace(/^v/i, '')) : '…';
  const st = $('aboutUpdateStatus');
  if (st && !st.dataset.touched) {
    st.textContent = 'Current build ' + (el.textContent || '') + '. Checks GitHub Releases; also auto-checks every 15 minutes.';
  }
}

function tile(cls, title, value, sub) {
  return `<div class="tile ${cls||''}"><span>${esc(title)}</span><b>${esc(value)}</b><span>${esc(sub||'')}</span></div>`;
}

function consoleTile(url) {
  const href = esc(url);
  return `<div class="tile wide"><span>Console</span><b><a href="${href}">${href}</a></b><span>full address</span></div>`;
}

function sdrTile(usb) {
  const all = usb || [];
  const sdrs = all.filter((u) => u.supported !== false);
  if (sdrs.length) {
    return ['ok', 'SDR', sdrs.length + ' stick' + (sdrs.length === 1 ? '' : 's'), sdrs.map((u) => u.name).join(', ')];
  }
  if (all.length) {
    return ['warn', 'SDR', 'USB seen', all.map((u) => u.name || ((u.vendorId||0).toString(16)+':'+((u.productId||0).toString(16)))).join(', ') + ' — not a known SDR'];
  }
  return ['bad', 'SDR', '0 USB', 'plug in a stick (OTG + powered hub)'];
}

// Legend: dark idle · blue heard · green open (must match index.html hint).
const WF_COLORS = ['#1a1f28', '#3b82f6', '#3dd68c'];

/**
 * Short pill labels keep row height stable. Longer why-text goes in `detail`
 * under the channel name (small muted line), not inside the pill.
 */
function liveState(c) {
  if (!c.enabled || c.status === 'disabled' || c.stage === 'disabled') {
    return { label: 'Disabled', cls: 'bad', detail: '' };
  }
  if (!c.receiver_id || /needs another|no receiver|No stick|Out of band/i.test(String(c.status || '') + ' ' + String(c.fault || ''))) {
    return { label: 'No stick', cls: 'warn', detail: (c.fault || 'needs another stick') };
  }
  if (c.stage === 'sending' || (c.tone_open && c.session_online) || (c.tone_open && (c.frames_sent || 0) > 0 && (c.last_sent_age_ms || 99999) < 2000)) {
    return { label: 'Sending', cls: 'ok', detail: '' };
  }
  if (c.tone_open || c.stage === 'receiving' || c.digital_sync) {
    return { label: 'Receiving', cls: 'ok', detail: '' };
  }
  if (c.carrier && !c.tone_open && String(c.tone_type || 'none').toLowerCase() !== 'none') {
    return { label: 'Signal', cls: 'warn', detail: 'tone mismatch' };
  }
  if (c.carrier || (c.stage && String(c.stage).indexOf('carrier') >= 0)) {
    return { label: 'Signal', cls: 'warn', detail: 'tone mismatch' };
  }
  return { label: 'Idle', cls: '', detail: '' };
}

function qualityLabel(q) {
  const s = String(q || '—');
  if (/clear/i.test(s)) return 'Clear';
  if (/choppy|usb|drop/i.test(s)) return 'Choppy';
  if (/noisy|encrypt/i.test(s)) return 'Noisy';
  if (s === '—' || !s) return '—';
  if (/clear|choppy|noisy/i.test(s)) return s;
  return '—';
}

function rfLabel(c, withUnit) {
  if (c.rf_db == null || c.rf_db <= -90) return '—';
  const n = Number(c.rf_db).toFixed(1);
  return withUnit ? (n + ' dB') : n;
}

function paintSpark(canvas, traf) {
  if (!canvas) return;
  const w = Math.max(1, canvas.clientWidth || canvas.width || 220);
  const h = canvas.height || 28;
  if (canvas.width !== w) canvas.width = w;
  const ctx = canvas.getContext('2d');
  if (!ctx) return;
  ctx.fillStyle = '#0a0e14';
  ctx.fillRect(0, 0, w, h);
  const n = (traf && traf.length) || 0;
  if (!n) return;
  // One column is a few seconds, so a transmission is a solid mark instead of a one-pixel line.
  const cols = Math.max(1, Math.min(n, Math.floor(w / 4)));
  for (let col = 0; col < cols; col++) {
    const a = Math.floor(col * n / cols);
    const b = Math.max(a + 1, Math.floor((col + 1) * n / cols));
    let v = 0;
    for (let i = a; i < b && i < n; i++) v = Math.max(v, traf[i] || 0);
    ctx.fillStyle = WF_COLORS[Math.min(2, v)] || WF_COLORS[0];
    const x = Math.floor(col * w / cols);
    const x2 = Math.floor((col + 1) * w / cols);
    ctx.fillRect(x, 0, Math.max(1, x2 - x), h);
  }
}

function channelToneLabel(c) {
  if (c.digital) return 'DMR';
  const mode = String(c.mode || 'NFM').toUpperCase();
  if (mode === 'AM') return 'AM';
  const tt = String(c.tone_type || 'none').toLowerCase();
  if (tt === 'ctcss' && c.tone_hz > 0) return 'CTCSS ' + Number(c.tone_hz).toFixed(1);
  if (tt === 'dcs' && String(c.dcs_code || '').trim()) return 'DCS ' + String(c.dcs_code).trim();
  return 'CSQ';
}

function channelFreqToneLabel(c) {
  return channelMhzLabel(c) + ' · ' + channelToneLabel(c);
}

function channelHint(c) {
  const mhz = (c.receive_mhz || c.frequency_mhz)
    ? Number(c.receive_mhz || c.frequency_mhz).toFixed(4) + ' MHz'
    : '—';
  const stage = c.stage || (c.carrier ? 'carrier' : 'idle');
  const bits = [mhz, channelToneLabel(c), stage];
  if (c.stage_detail) bits.push(c.stage_detail);
  else {
    bits.push('calls ' + (c.calls || 0));
    bits.push('unit ' + (c.last_unit_id || '—'));
    bits.push(c.quality || '—');
  }
  if (!c.digital && c.carrier) bits.push('carrier');
  if (!c.digital && c.squelch_noise != null && c.squelch_noise >= 0) bits.push('noise ' + Number(c.squelch_noise).toFixed(3));
  if (c.digital && c.last_talkgroup) bits.push('TG ' + c.last_talkgroup);
  if (c.unrouted) bits.push('unrouted');
  if (c.encrypted) bits.push('encrypted');
  return bits.join(' · ');
}

function stageBadgeClass(stage) {
  if (!stage) return '';
  if (stage === 'sending' || stage === 'Open') return 'ok';
  if (stage.indexOf('carrier') >= 0 || stage.indexOf('sync') >= 0 || stage === 'unrouted' || stage === 'encrypted') return 'warn';
  if (stage === 'disabled') return 'bad';
  return '';
}

function channelParkKind(c) {
  const status = String(c.status || '');
  const stage = String(c.stage || '');
  if (!c.enabled || status === 'disabled' || stage === 'disabled') return 'disabled';
  if (/needs another/i.test(status) || /no receiver/i.test(c.fault || '') || (!c.receiver_id && c.enabled !== false && /Need/i.test(status))) {
    return 'needs';
  }
  return 'active';
}

function channelMhzLabel(c) {
  const mhz = c.receive_mhz || c.frequency_mhz;
  return mhz ? Number(mhz).toFixed(4) + ' MHz' : '—';
}

function renderParkedPills(el, groups) {
  if (!el) return;
  const disabled = groups.disabled || [];
  const needs = groups.needs || [];
  if (!disabled.length && !needs.length) {
    el.classList.add('hide');
    el.innerHTML = '';
    return;
  }
  el.classList.remove('hide');
  let html = '';
  if (disabled.length) {
    html += '<div class="ch-parked-group"><h4>Disabled</h4><div class="ch-parked-row">' +
      disabled.map((c) =>
        `<span class="ch-mini disabled" title="${esc((c.name || c.id) + ' · ' + channelFreqToneLabel(c))}"><b>${esc(c.name || c.id)}</b><em>${esc(channelFreqToneLabel(c))}</em></span>`
      ).join('') + '</div></div>';
  }
  if (needs.length) {
    html += '<div class="ch-parked-group"><h4>Needs another stick</h4><div class="ch-parked-row">' +
      needs.map((c) =>
        `<span class="ch-mini needs-stick" title="${esc(c.fault || c.status || channelFreqToneLabel(c))}"><b>${esc(c.name || c.id)}</b><em>${esc(channelFreqToneLabel(c))} · ${esc(c.status || 'needs stick')}</em></span>`
      ).join('') + '</div></div>';
  }
  el.innerHTML = html;
}

function partitionChannels(chans) {
  const active = [];
  const disabled = [];
  const needs = [];
  (chans || []).forEach((c) => {
    const kind = channelParkKind(c);
    if (kind === 'disabled') disabled.push(c);
    else if (kind === 'needs') needs.push(c);
    else active.push(c);
  });
  return { active, disabled, needs };
}

function renderDiagnostics(st) {
  const audio = st.audio || {};
  const reps = (audio.repeaters || (st.digital && st.digital.repeaters) || []);
  const repBox = $('audioRepeaters');
  if (repBox) {
    repBox.innerHTML = reps.length
      ? reps.map((r) =>
          `<div class="rxchip"><b>${Number(r.receive_mhz || 0).toFixed(4)} MHz · <span class="bd ${r.sync ? 'ok' : ''}">${r.sync ? 'sync' : 'idle'}</span></b>` +
          `<em>${esc(r.detail || '')} · TG ${esc(r.last_talkgroup || '—')} · syncs ${r.sync_count || 0}` +
          (r.voice_sync_count != null ? ` · V ${r.voice_sync_count}` : '') +
          (r.data_sync_count != null ? ` · D ${r.data_sync_count}` : '') +
          ` · LC ${r.lc_hits || 0} · errs ${r.voice_errs || 0} · slice ${r.slice_rejects || 0}` +
          (r.rf_db != null && r.rf_db > -90 ? ` · ${Number(r.rf_db).toFixed(1)} dB` : '') +
          ` · ${r.decode_us || 0} µs</em></div>`
        ).join('')
      : '<span class="hint">No DMR sites.</span>';
  }
  const log = $('audioLog');
  if (log) {
    const events = audio.events || [];
    log.textContent = events.length
      ? events.map((e) => {
          const t = e.at ? new Date(e.at).toLocaleTimeString() : '';
          return `${t}  ${e.channel || '—'}  ${e.kind || ''}  ${e.message || ''}`;
        }).join('\n')
      : 'No audio events yet.';
  }
}

function renderPhoneStats(st) {
  const sys = st.system || {};
  const phone = (st.audio && st.audio.phone) || {};
  const cpu = phone.cpu_pct != null && phone.cpu_pct >= 0 ? phone.cpu_pct : sys.cpu_pct;
  const ramUsed = phone.ram_used_mb != null && phone.ram_used_mb >= 0 ? phone.ram_used_mb : sys.ram_used_mb;
  const ramAvail = phone.ram_avail_mb != null && phone.ram_avail_mb >= 0 ? phone.ram_avail_mb : sys.ram_avail_mb;
  const thermal = phone.thermal_status || sys.thermal_status || '—';
  const tickPct = phone.tick_used_pct != null ? phone.tick_used_pct : sys.tick_used_pct;
  const tickUsed = phone.tick_used_us != null ? phone.tick_used_us : sys.tick_used_us;
  const tickBudget = phone.tick_budget_us != null ? phone.tick_budget_us : sys.tick_budget_us;
  const el = $('phoneMet');
  if (!el) return;
  const tickCls = tickPct > 90 ? 'bad' : (tickPct > 60 ? 'warn' : 'ok');
  const thermCls = (thermal === 'severe' || thermal === 'critical' || thermal === 'emergency') ? 'bad'
    : (thermal === 'moderate' || thermal === 'light' ? 'warn' : '');
  el.innerHTML =
    tile(cpu >= 85 ? 'warn' : '', 'CPU', cpu >= 0 ? (Number(cpu).toFixed(1) + '%') : '—', 'process share') +
    tile('', 'RAM', (ramUsed >= 0 ? ramUsed + ' MB' : '—'), ramAvail >= 0 ? (ramAvail + ' MB free') : '') +
    tile(thermCls, 'Thermal', thermal, 'PowerManager') +
    tile(tickCls, 'Tick budget', tickPct != null ? (Number(tickPct).toFixed(1) + '%') : '—',
      (tickUsed != null ? tickUsed : '—') + ' / ' + (tickBudget != null ? tickBudget : 60000) + ' µs');
}

function renderUsb(usb) {
  const el = $('usbStrip');
  if (!el) return;
  const all = usb || [];
  if (!all.length) {
    el.innerHTML = '<span class="hint">No USB devices attached.</span>';
    return;
  }
  el.innerHTML = all.map((u) => {
    const vid = u.vendor_hex || ((u.vendorId || 0).toString(16).padStart(4, '0'));
    const pid = u.product_hex || ((u.productId || 0).toString(16).padStart(4, '0'));
    const perm = u.has_permission ? 'granted' : 'denied';
    const cls = u.has_permission ? 'ok' : 'bad';
    const support = u.supported === false ? ' · unsupported' : '';
    return `<div class="rxchip"><b>${esc(u.name || 'USB')} · <span class="bd ${cls}">${perm}</span></b>` +
      `<em>${vid}:${pid}${support} · ${esc(u.serial || '')}</em></div>`;
  }).join('');
}

function renderChannels(chans) {
  const cards = $('chCards');
  const table = $('chTable');
  const parts = partitionChannels(chans);
  const active = parts.active;
  renderParkedPills($('chParked'), parts);
  const sig = active.map((c) => c.id).join('\n') + '|d:' + parts.disabled.map((c) => c.id).join(',') + '|n:' + parts.needs.map((c) => c.id).join(',');
  if (cards.dataset.sig !== sig) {
    cards.dataset.sig = sig;
    cards.innerHTML = active.length ? active.map((c) =>
      `<div class="chcard" data-id="${esc(c.id)}"><div class="top"><b></b><span class="bd"></span></div>` +
      `<div class="hint"></div><div class="state-detail hide"></div><div class="ch-fault hide"></div>` +
      `<canvas class="ch-wf" data-ch="${esc(c.id)}" width="320" height="28" aria-hidden="true"></canvas></div>`
    ).join('') : '<p class="hint">No active channels.</p>';
    table.innerHTML = '<table class="livech"><thead><tr>' +
      '<th class="nm">Name</th><th class="num">Calls</th><th class="num">dB</th><th class="num">Last</th>' +
      '<th class="mesh">Mesh</th><th class="qual">Qual</th><th class="traf">Traffic</th><th class="st">State</th>' +
      '</tr></thead><tbody>' +
      active.map((c) =>
        `<tr data-id="${esc(c.id)}">` +
        `<td class="nmcell"><div class="nm"></div><div class="meta"></div><div class="state-detail hide"></div></td>` +
        `<td class="calls num"></td><td class="sig num"></td><td class="heard num"></td>` +
        `<td class="mesh"></td><td class="qual"></td>` +
        `<td class="traf"><div class="ch-fault hide"></div><canvas class="ch-wf" data-ch="${esc(c.id)}" width="220" height="18" aria-hidden="true"></canvas></td>` +
        `<td class="st"><span class="bd"></span></td></tr>`
      ).join('') + '</tbody></table>';
  }
  active.forEach((c) => {
    const st = liveState(c);
    const meshOnline = c.session_online || false;
    const tgBit = (c.digital && c.last_talkgroup) ? ('TG ' + c.last_talkgroup) : '';
    const metaBits = [
      channelMhzLabel(c).replace(/ MHz$/i, ''),
      channelToneLabel(c),
      tgBit,
    ].filter(Boolean);
    const metaLine = metaBits.join(' · ');
    const detailLine = st.detail || '';
    const card = cards.querySelector('.chcard[data-id="' + c.id + '"]');
    if (card) {
      card.querySelector('b').textContent = c.name || '';
      const bd = card.querySelector('.bd');
      bd.className = 'bd ' + st.cls;
      bd.textContent = st.label;
      const heard = (c.last_heard_age_ms != null && c.last_heard_age_ms >= 0)
        ? (Math.round(c.last_heard_age_ms / 1000) + 's ago')
        : '—';
      card.querySelector('.hint').textContent =
        metaLine +
        ' · ' + rfLabel(c, true) + ' · ' + heard +
        ' · calls ' + (c.calls || 0) +
        ' · ' + qualityLabel(c.quality);
      const det = card.querySelector('.state-detail');
      if (det) {
        det.textContent = detailLine;
        det.classList.toggle('hide', !detailLine);
      }
      const fault = card.querySelector('.ch-fault');
      fault.textContent = c.fault || '';
      fault.classList.toggle('hide', !c.fault);
    }
    const row = table.querySelector('tr[data-id="' + c.id + '"]');
    if (!row) return;
    row.querySelector('.nm').textContent = c.name || '';
    const meta = row.querySelector('.meta');
    if (meta) meta.textContent = metaLine;
    const det = row.querySelector('.state-detail');
    if (det) {
      det.textContent = detailLine;
      det.classList.toggle('hide', !detailLine);
    }
    const bd = row.querySelector('.bd');
    bd.className = 'bd ' + st.cls;
    bd.textContent = st.label;
    const sig = row.querySelector('.sig');
    if (sig) sig.textContent = rfLabel(c, false);
    const callsEl = row.querySelector('.calls');
    if (callsEl) callsEl.textContent = String(c.calls || 0);
    const heardEl = row.querySelector('.heard');
    if (heardEl) {
      heardEl.textContent = (c.last_heard_age_ms != null && c.last_heard_age_ms >= 0)
        ? (Math.round(c.last_heard_age_ms / 1000) + 's')
        : '—';
    }
    const mesh = row.querySelector('.mesh');
    if (mesh) {
      mesh.innerHTML = `<span class="dot ${meshOnline ? 'ok' : ''}" title="MeshRelay"></span>`;
    }
    row.querySelector('.qual').textContent = qualityLabel(c.quality);
    const fault = row.querySelector('.ch-fault');
    fault.textContent = c.fault || '';
    fault.classList.toggle('hide', !c.fault);
  });
  const paint = () => paintChannelSparks(active);
  if (cards.dataset.painted === sig) paint();
  else {
    cards.dataset.painted = sig;
    requestAnimationFrame(paint);
  }
}

function paintChannelSparks(channels) {
  const byId = {};
  (channels || []).forEach((c) => { byId[c.id] = c.traffic || []; });
  document.querySelectorAll('canvas.ch-wf[data-ch]').forEach((el) => {
    paintSpark(el, byId[el.dataset.ch] || []);
  });
}

function connectionCounts(st) {
  const sessions = st.sessions || [];
  const mrsOnline = sessions.filter((s) => s.online).length;
  const mrsTotal = sessions.length;
  const tak = st.tak || {};
  const takOnline = tak.connected || (tak.online ? 1 : 0);
  const takTotal = tak.configured != null
    ? tak.configured
    : (tak.enabled && tak.host ? 1 : 0);
  return { mrsOnline, mrsTotal, takOnline, takTotal, tak };
}

function setConnPill(dotId, stateId, pillId, label, online, total) {
  const dot = $(dotId);
  const state = $(stateId);
  const pill = $(pillId);
  if (!state) return;
  let cls = 'bad';
  let text = label + ' 0';
  if (total <= 0) {
    cls = '';
    text = label + ' —';
  } else if (online >= total) {
    cls = 'ok';
    text = label + ' ' + online;
  } else if (online > 0) {
    cls = 'warn';
    text = label + ' ' + online + '/' + total;
  } else {
    cls = 'bad';
    text = label + ' 0/' + total;
  }
  if (dot) dot.className = 'dot ' + cls;
  state.textContent = text;
  if (pill) {
    pill.className = 'pill' + (cls ? ' ' + cls : '');
  }
}

function renderHeader(st) {
  const sys = st.system || {};
  $('htitle').textContent = (cfg && cfg.ui_title) || 'Mesh Relay Feeder';
  $('hver').textContent = sys.version || '';
  $('up').textContent = st.paused ? 'paused' : 'running';
  const counts = connectionCounts(st);
  setConnPill('mrsDot', 'mrsState', 'mrsPill', 'MRS', counts.mrsOnline, counts.mrsTotal);
  setConnPill('takDot', 'takState', 'takPill', 'TAK', counts.takOnline, counts.takTotal);
}

function renderAttention(elId, st) {
  const el = $(elId);
  if (!el) return;
  const sys = st.system || {};
  const notes = (st.assignment && st.assignment.notes) || [];
  const debug = (sys && sys.debug_note) || '';
  const dig = st.digital || {};
  const attBits = notes.slice();
  if (debug) attBits.push(debug);
  if (dig.enabled && dig.detail) attBits.push(dig.detail);
  if (attBits.length) {
    el.classList.remove('hide');
    el.textContent = attBits.join(' · ');
  } else el.classList.add('hide');
}

function renderDashboard(st) {
  const sys = st.system || {};
  renderAttention('attention', st);
  const counts = connectionCounts(st);
  const open = (st.channels || []).filter((c) => c.tone_open).length;
  if ($('met')) {
    $('met').innerHTML =
      tile(sys.battery_charging ? 'ok' : 'warn', 'Power', sys.battery_charging ? 'charging' : 'battery', (sys.battery_pct >= 0 ? sys.battery_pct + '%' : '')) +
      tile(...sdrTile(st.usb || [])) +
      tile(open ? 'ok' : '', 'Tone open', open + ' / ' + (st.channels || []).length, 'active channels') +
      tile(st.digital && st.digital.receiving ? 'warn' : '', 'Digital', (st.digital && st.digital.detail) || 'off', st.digital && st.digital.last_talkgroup ? ('TG ' + st.digital.last_talkgroup) : (st.digital && st.digital.channel_energy != null ? ('E ' + Number(st.digital.channel_energy).toFixed(3)) : ''));
  }
  if ($('connMet')) {
    const mrsCls = counts.mrsTotal <= 0 ? '' : (counts.mrsOnline >= counts.mrsTotal ? 'ok' : (counts.mrsOnline ? 'warn' : 'bad'));
    const takCls = counts.takTotal <= 0 ? '' : (counts.takOnline >= counts.takTotal ? 'ok' : 'bad');
    const tak = counts.tak;
    $('connMet').innerHTML =
      tile(mrsCls, 'MRS', counts.mrsTotal ? (counts.mrsOnline + ' / ' + counts.mrsTotal) : '—', 'MeshRelay sessions') +
      tile(takCls, 'TAK', counts.takTotal ? (counts.takOnline + ' / ' + counts.takTotal) : '—', tak.detail || (tak.host || 'not configured'));
  }
  renderPhoneStats(st);
  renderUsb(st.usb || []);

  const rx = (st.receivers || []);
  if ($('rxStrip')) {
    $('rxStrip').innerHTML = rx.length ? rx.map((r) =>
      `<div class="rxchip"><b>${esc(r.label || r.id)} · <span class="bd ${r.status === 'In use' ? 'ok' : ''}">${esc(r.status)}</span></b>` +
      `<em>${r.center_mhz ? r.center_mhz.toFixed(3) + ' MHz' : '—'} · ${r.channel_count || 0} ch · ${esc(r.profile)}` +
      (r.rate_msps ? ` · ${Number(r.rate_msps).toFixed(2)} Msps` : '') +
      (r.live_msps ? ` · live ${Number(r.live_msps).toFixed(2)}` : '') +
      (r.loss_pct != null && r.loss_pct > 0 ? ` · loss ${Number(r.loss_pct).toFixed(1)}%` : '') +
      (r.queue_depth != null ? ` · q ${r.queue_depth}` : '') +
      (r.iq_source ? ` · IQ ${esc(r.iq_source)}` : '') +
      (r.sample_drops ? ` · drops ${r.sample_drops}` : '') +
      (r.drops_per_sec ? ` · ${Number(r.drops_per_sec).toFixed(1)}/s` : '') +
      (r.sim_fallbacks ? ` · sim ${r.sim_fallbacks}` : '') +
      (r.usb_frames ? ` · usb ${r.usb_frames}` : '') + `</em></div>`
    ).join('') : '<span class="hint">No receivers yet. Plug in SDRs or add channels in Setup.</span>';
  }

  if ($('cfgSource')) {
    const when = sys.config_applied_at ? new Date(sys.config_applied_at).toLocaleString() : 'never';
    $('cfgSource').textContent = `Config ${sys.config_source || 'empty'} · applied ${when}` +
      (sys.wifi_ip ? ` · Wi-Fi ${sys.wifi_ip}` : '') +
      (sys.tailscale_ip ? ` · Tailscale ${sys.tailscale_ip}` : '');
  }
  if ($('sysMet')) {
    $('sysMet').innerHTML =
      tile('', 'Wi-Fi', sys.wifi_ip || '—', 'LAN console') +
      tile(sys.tailscale_ip ? 'ok' : '', 'Tailscale', sys.tailscale_ip || '—', 'install from Play Store') +
      tile('ok', 'Mode', 'Receive only', 'TX disarmed') +
      consoleTile(sys.console_url || 'http://127.0.0.1:8820/');
  }
}

function renderLive(st) {
  renderHeader(st);
  renderAttention('attentionLive', st);
  renderDiagnostics(st);
  // Merge session online onto channels for Mesh dots / Sending state.
  const sess = st.sessions || [];
  const onlineByCh = {};
  sess.forEach((s) => {
    if (s.channel_id && s.online) onlineByCh[s.channel_id] = true;
  });
  const audioCh = ((st.audio || {}).channels || []);
  const audioById = {};
  audioCh.forEach((c) => { audioById[c.id] = c; });
  const chans = (st.channels || []).slice().sort((a, b) => String(a.name || '').localeCompare(String(b.name || '')));
  chans.forEach((c) => {
    c.session_online = onlineByCh[c.id] || (audioById[c.id] && audioById[c.id].session_online);
    if (audioById[c.id]) {
      c.frames_sent = audioById[c.id].frames_sent;
      c.last_sent_age_ms = audioById[c.id].last_sent_age_ms;
    }
  });
  renderChannels(chans);
}

function channelEditor(c, i) {
  return `<div class="chn" data-i="${i}"><div class="g">
    <div class="full"><label class="l">Name</label><input data-f="name" value="${esc(c.name)}" placeholder="Dispatch"></div>
    <div><label class="l">ID</label><input data-f="id" value="${esc(c.id)}" placeholder="dispatch"></div>
    <div><label class="l">MHz</label><input data-f="frequency_mhz" type="number" step="0.0001" value="${c.frequency_mhz ?? ''}" placeholder="154.000"></div>
    <div><label class="l">Mode</label><select data-f="mode">
      <option value="NFM" ${(c.mode||'NFM')==='NFM'?'selected':''}>NFM</option>
      <option value="AM" ${c.mode==='AM'?'selected':''}>AM (airband)</option>
    </select></div>
    <div><label class="l">Tone</label><select data-f="tone_type">
      <option value="none" ${c.tone_type==='none'?'selected':''}>None / CSQ</option>
      <option value="ctcss" ${c.tone_type==='ctcss'?'selected':''}>CTCSS</option>
      <option value="dcs" ${c.tone_type==='dcs'?'selected':''}>DCS</option>
    </select></div>
    <div><label class="l">Tone Hz</label><input data-f="tone_hz" type="number" step="0.1" value="${c.tone_hz ?? ''}"></div>
    <div><label class="l">DCS code</label><input data-f="dcs_code" value="${esc(c.dcs_code||'')}"></div>
    <div><label class="l">Talkgroup</label><input data-f="talkgroup" value="${esc(c.talkgroup||'')}"></div>
    <div><label class="l">System ID</label><input data-f="system_id" value="${esc(c.system_id||'')}"></div>
    <div><label class="l">Priority</label><input data-f="priority" type="number" value="${c.priority ?? 50}"></div>
  </div>
  <div class="row">
    <label class="sw"><input type="checkbox" data-f="enabled" ${c.enabled?'checked':''}><i></i>Enabled</label>
    <label class="sw"><input type="checkbox" data-f="digital" ${c.digital?'checked':''}><i></i>Digital</label>
    <button type="button" class="s danger" data-rm-ch="${i}">Remove</button>
  </div></div>`;
}

function serverEditor(s, i) {
  const feeds = (s.feeds||[]).map((f,j) => feedRow(i,j,f)).join('');
  return `<div class="chn" data-si="${i}"><div class="g">
    <div><label class="l">ID</label><input data-sf="id" value="${esc(s.id)}" placeholder="primary"></div>
    <div><label class="l">Host</label><input data-sf="host" value="${esc(s.host)}" placeholder="meshrelay.example.com"></div>
    <div><label class="l">UDP port</label><input data-sf="port" type="number" value="${s.port||5000}"></div>
    <div><label class="l">Agency ID</label><input data-sf="agency" value="${esc(s.agency||'')}"></div>
  </div><h3>Feeds</h3>${feeds}
  <div class="row"><button type="button" class="s" data-add-feed="${i}">Add feed</button>
  <button type="button" class="s" data-rm-srv="${i}">Remove server</button></div></div>`;
}

function feedRow(si, fi, f) {
  const opts = (cfg.channels||[]).map((c) => `<option value="${esc(c.id)}" ${c.id===f.channel_id?'selected':''}>${esc(c.name||c.id)}</option>`).join('');
  return `<div class="chn" data-fi="${fi}" style="background:var(--field)"><div class="g">
    <div><label class="l">Channel</label><select data-ff="channel_id">${opts}</select></div>
    <div><label class="l">LMR username</label><input data-ff="lmr_username" value="${esc(f.lmr_username||'')}"></div>
    <div><label class="l">LMR password</label><input data-ff="lmr_password" type="password" placeholder="unchanged if blank"></div>
    <div><label class="l">Zello inject user</label><input data-ff="zello_username" value="${esc(f.zello_username||'')}"></div>
    <div><label class="l">Zello password</label><input data-ff="zello_password" type="password" placeholder="unchanged if blank"></div>
    <div><label class="l">Zello mesh ch</label><input data-ff="zello_mesh_channel" type="number" value="${f.zello_mesh_channel||''}" placeholder="150-199"></div>
  </div></div>`;
}

function systemEditor(s, i) {
  return `<div class="chn" data-syi="${i}"><div class="g">
    <div><label class="l">ID</label><input data-yf="id" value="${esc(s.id||'')}"></div>
    <div><label class="l">Name</label><input data-yf="name" value="${esc(s.name||'')}"></div>
    <div><label class="l">Protocol</label><select data-yf="protocol"><option value="dmr" ${s.protocol!=='p25'?'selected':''}>DMR</option><option value="p25" ${s.protocol==='p25'?'selected':''}>P25</option></select></div>
    <div><label class="l">Kind</label><select data-yf="kind"><option value="conventional" ${s.kind==='conventional'?'selected':''}>Conventional</option><option value="trunked" ${s.kind==='trunked'?'selected':''}>Trunked</option></select></div>
    <div class="full"><label class="l">Frequencies MHz (comma)</label><input data-yf="freqs" value="${esc((s.frequencies_mhz||[]).join(', '))}"></div>
    <div class="full"><label class="l">Control MHz (trunked)</label><input data-yf="control" value="${esc((s.control_mhz||[]).join(', '))}"></div>
  </div><div class="row"><button type="button" class="s" data-rm-sys="${i}">Remove</button></div></div>`;
}

function routeEditor(r, i) {
  return `<div class="chn" data-ri="${i}"><div class="g">
    <div><label class="l">Talkgroup</label><input data-rf="talkgroup" value="${esc(r.talkgroup||'')}"></div>
    <div><label class="l">Channel ID</label><input data-rf="channel_id" value="${esc(r.channel_id||'')}"></div>
    <div><label class="l">Label</label><input data-rf="label" value="${esc(r.label||'')}"></div>
  </div><div class="row"><button type="button" class="s" data-rm-route="${i}">Remove</button></div></div>`;
}

function renderSetup() {
  if (!cfg) return;
  suppressDirty = true;
  $('chEditors').innerHTML = (cfg.channels||[]).map(channelEditor).join('');
  $('s_ch').textContent = (cfg.channels||[]).length + ' channels';
  $('srvEditors').innerHTML = (cfg.servers||[]).map(serverEditor).join('');
  $('s_srv').textContent = (cfg.servers||[]).length + ' servers';
  $('sysEditors').innerHTML = (cfg.systems||[]).map(systemEditor).join('');
  $('s_sysdig').textContent = (cfg.systems||[]).length + ' systems';
  $('digRoutes').innerHTML = ((cfg.digital&&cfg.digital.routes)||[]).map(routeEditor).join('');
  $('tak_en').checked = !!(cfg.tak && cfg.tak.enabled);
  $('tak_host').value = (cfg.tak && cfg.tak.host) || '';
  $('tak_port').value = (cfg.tak && cfg.tak.port) || 8089;
  $('tak_cs').value = (cfg.tak && cfg.tak.callsign) || '';
  $('tak_allow').value = ((cfg.tak && cfg.tak.allowlist) || []).join(',');
  $('listen').value = cfg.status_listen || '0.0.0.0:8820';
  $('opus_hz').value = String(cfg.opus_hz || 16000);
  $('preroll').value = cfg.preroll_ms || 400;
  $('hang').value = cfg.hang_ms || 800;
  $('ui_title').value = cfg.ui_title || '';
  suppressDirty = false;
  markFieldBaseline();
}

function collectConfig() {
  const channels = [...document.querySelectorAll('#chEditors .chn')].map((card) => {
    const g = (n) => card.querySelector(`[data-f="${n}"]`);
    const read = (n) => { const el = g(n); return el ? el.value : ''; };
    const idEl = g('id');
    let id = (idEl && idEl.value.trim()) || '';
    const name = read('name').trim() || 'Channel';
    if (!id) id = name.toLowerCase().replace(/[^a-z0-9]+/g, '_').replace(/^_|_$/g, '') || ('ch_' + Date.now());
    const prev = (cfg.channels || []).find((c) => c.id === id) || {};
    return {
      ...prev,
      id, name,
      frequency_mhz: read('frequency_mhz').trim() === '' ? NaN : Number(read('frequency_mhz')),
      tone_type: read('tone_type') || 'none',
      tone_hz: read('tone_hz').trim() === '' ? 0 : Number(read('tone_hz')),
      dcs_code: read('dcs_code'),
      talkgroup: read('talkgroup'),
      system_id: read('system_id'),
      priority: Number(read('priority') || 50),
      enabled: !!(g('enabled') && g('enabled').checked),
      digital: !!(g('digital') && g('digital').checked),
      mode: read('mode') || 'NFM',
    };
  });
  const servers = [...document.querySelectorAll('#srvEditors .chn[data-si]')].map((card) => {
    const g = (n) => card.querySelector(`[data-sf="${n}"]`);
    const feeds = [...card.querySelectorAll('[data-fi]')].map((fr) => {
      const f = (n) => fr.querySelector(`[data-ff="${n}"]`);
      const fv = (n) => { const el = f(n); return el ? el.value : ''; };
      return {
        channel_id: fv('channel_id'),
        lmr_username: fv('lmr_username'),
        lmr_password: fv('lmr_password'),
        zello_username: fv('zello_username'),
        zello_password: fv('zello_password'),
        zello_mesh_channel: Number(fv('zello_mesh_channel') || 0),
      };
    });
    const id = (g('id') && g('id').value) || 'primary';
    const prev = (cfg.servers || []).find((s) => s.id === id) || {};
    return {
      ...prev,
      id,
      host: g('host') ? g('host').value : '',
      port: Number((g('port') && g('port').value) || 5000),
      agency: g('agency') ? g('agency').value : '',
      enabled: true,
      feeds,
    };
  });
  const systems = [...document.querySelectorAll('#sysEditors .chn')].map((card) => {
    const g = (n) => card.querySelector(`[data-yf="${n}"]`);
    const split = (s) => (s || '').split(',').map((x) => Number(x.trim())).filter((n) => n > 0);
    return {
      id: g('id').value,
      name: g('name').value,
      protocol: g('protocol').value,
      kind: g('kind').value,
      frequencies_mhz: split(g('freqs').value),
      control_mhz: split(g('control').value),
    };
  });
  const routes = [...document.querySelectorAll('#digRoutes .chn')].map((card) => {
    const g = (n) => card.querySelector(`[data-rf="${n}"]`);
    return { talkgroup: g('talkgroup').value, channel_id: g('channel_id').value, label: g('label').value };
  });
  // Reject empty / invalid MHz so blank fields are not stored as 0.
  for (const ch of channels) {
    const mhz = Number(ch.frequency_mhz);
    if (!Number.isFinite(mhz) || mhz <= 0) {
      throw new Error('Channel "' + (ch.name || ch.id || '?') + '" needs a frequency in MHz');
    }
    ch.frequency_mhz = mhz;
    if (ch.tone_hz != null && ch.tone_hz !== '') {
      const th = Number(ch.tone_hz);
      ch.tone_hz = Number.isFinite(th) ? th : 0;
    }
  }
  return {
    ...cfg,
    ui_title: $('ui_title').value,
    status_listen: $('listen').value,
    console_password: '',
    opus_hz: Number($('opus_hz').value || 16000),
    preroll_ms: Number($('preroll').value || 400),
    hang_ms: Number($('hang').value || 800),
    channels, servers, systems,
    digital: { enabled: true, routes },
    tak: {
      enabled: $('tak_en').checked,
      host: $('tak_host').value,
      port: Number($('tak_port').value || 8089),
      callsign: $('tak_cs').value,
      allowlist: $('tak_allow').value.split(',').map((s) => s.trim()).filter(Boolean),
    },
  };
}

async function refresh() {
  const st = await api('/api/status');
  renderHeader(st);
  const live = !$('viewLive').classList.contains('hide');
  const dash = !$('viewDashboard').classList.contains('hide');
  const setup = !$('viewSetup').classList.contains('hide');
  const about = !$('viewAbout').classList.contains('hide');
  if (live) renderLive(st);
  if (dash) renderDashboard(st);
  if (setup) renderReceiversInventory(st);
  if (about) fillAbout();
}

function renderReceiversInventory(st) {
  const el = $('rxInventory');
  if (!el) return;
  const configured = (cfg && cfg.receivers) || [];
  const usb = st.usb || [];
  const attached = new Set(usb.map((u) => String(u.serial || '').trim()).filter(Boolean));
  const live = st.receivers || [];
  if (!configured.length && !live.length && !usb.length) {
    el.innerHTML = '<span class="hint">No receivers configured. Plug in SDRs or add channels.</span>';
    return;
  }
  const rows = [];
  configured.forEach((r) => {
    const ser = String(r.serial || '').trim();
    const present = ser && attached.has(ser);
    rows.push(`<div class="rxchip"><b>${esc(r.label || ser || 'receiver')} · <span class="bd ${present ? 'ok' : 'bad'}">${present ? 'attached' : 'missing'}</span></b>` +
      `<em>serial ${esc(ser || '—')} · ${esc(r.profile || '')}` +
      (r.center_mhz ? ` · ${Number(r.center_mhz).toFixed(3)} MHz` : '') + `</em></div>`);
  });
  usb.forEach((u) => {
    const ser = String(u.serial || '').trim();
    if (!ser) return;
    const known = configured.some((r) => String(r.serial || '').trim() === ser);
    if (known) return;
    rows.push(`<div class="rxchip"><b>${esc(u.name || 'USB')} · <span class="bd ok">extra</span></b>` +
      `<em>serial ${esc(ser)} · not in config</em></div>`);
  });
  live.forEach((r) => {
    if (configured.some((c) => String(c.serial || '') === String(r.serial || ''))) return;
    rows.push(`<div class="rxchip"><b>${esc(r.label || r.id)} · <span class="bd">${esc(r.status)}</span></b>` +
      `<em>${esc(r.serial || '')} · live ${Number(r.live_msps || 0).toFixed(2)} / ${Number(r.rate_msps || 0).toFixed(2)} Msps` +
      (r.loss_pct ? ` · loss ${Number(r.loss_pct).toFixed(1)}%` : '') + `</em></div>`);
  });
  el.innerHTML = rows.join('') || '<span class="hint">No receiver rows.</span>';
}

async function loadConfig() {
  cfg = await api('/api/config');
  renderSetup();
  setDirty(false);
}

function wire() {
  document.querySelectorAll('[data-nav]').forEach((b) => b.addEventListener('click', () => setView(b.dataset.nav)));
  window.addEventListener('hashchange', () => {
    const hash = (location.hash || '').replace(/^#/, '').toLowerCase();
    if (hash === 'about' || hash === 'setup' || hash === 'live' || hash === 'dashboard') setView(hash);
  });
  document.querySelectorAll('.cl > h2').forEach((h) => h.addEventListener('click', () => h.parentElement.classList.toggle('open')));
  $('expandAll').onclick = () => document.querySelectorAll('.cl').forEach((c) => c.classList.add('open'));
  $('collapseAll').onclick = () => document.querySelectorAll('.cl').forEach((c) => c.classList.remove('open'));
  $('viewSetup').addEventListener('input', (e) => {
    if (suppressDirty) return;
    const el = e.target;
    if (!el || !el.matches || !el.matches('input, select, textarea') || isToggleField(el)) return;
    paintField(el);
  });
  $('viewSetup').addEventListener('focusout', (e) => {
    if (suppressDirty) return;
    const el = e.target;
    if (!el || !el.classList || isToggleField(el)) return;
    if (el.classList.contains('field-dirty')) queueSave(el);
  });
  $('viewSetup').addEventListener('change', (e) => {
    if (suppressDirty) return;
    const el = e.target;
    if (!isToggleField(el)) return;
    paintField(el);
    if (el.classList.contains('field-dirty')) queueSave(el);
  });
  $('addChannel').onclick = () => { cfg.channels = cfg.channels || []; cfg.channels.push({ enabled: true, tone_type: 'none', mode: 'NFM', priority: 50 }); renderSetup(); queueSave(); };
  const mergePreset = (list) => {
    cfg.channels = cfg.channels || [];
    const have = new Set(cfg.channels.map((c) => c.id));
    let added = false;
    list.forEach((c) => { if (!have.has(c.id)) { cfg.channels.push(c); added = true; } });
    renderSetup();
    if (added) queueSave();
  };
  $('addVhfMutual').onclick = () => mergePreset([
    { id:'vcall10', name:'VCALL10', frequency_mhz:155.7525, tone_type:'none', enabled:true, mode:'NFM', priority:40 },
    { id:'vtac11', name:'VTAC11', frequency_mhz:151.1375, tone_type:'none', enabled:true, mode:'NFM', priority:41 },
    { id:'vtac12', name:'VTAC12', frequency_mhz:154.4525, tone_type:'none', enabled:true, mode:'NFM', priority:42 },
    { id:'vtac13', name:'VTAC13', frequency_mhz:158.7375, tone_type:'none', enabled:true, mode:'NFM', priority:43 },
    { id:'vtac14', name:'VTAC14', frequency_mhz:159.4725, tone_type:'none', enabled:true, mode:'NFM', priority:44 },
  ]);
  $('addUhfMutual').onclick = () => mergePreset([
    { id:'ucall40', name:'UCALL40', frequency_mhz:453.2125, tone_type:'none', enabled:true, mode:'NFM', priority:50 },
    { id:'utac41', name:'UTAC41', frequency_mhz:453.4625, tone_type:'none', enabled:true, mode:'NFM', priority:51 },
    { id:'utac42', name:'UTAC42', frequency_mhz:453.7125, tone_type:'none', enabled:true, mode:'NFM', priority:52 },
    { id:'utac43', name:'UTAC43', frequency_mhz:453.8625, tone_type:'none', enabled:true, mode:'NFM', priority:53 },
  ]);
  // FAA/AirNav: KTRI tower/ground/approach + 0A9 CTAF/AWOS. TRI pins spread ~150–200 m so map icons do not stack.
  $('addAirband').onclick = () => mergePreset([
    { id:'tn_tri_atis', name:'TRI ATIS', frequency_mhz:118.25, tone_type:'none', enabled:true, mode:'AM', priority:20, lat:36.475209, lon:-82.409200, address:'Tri-Cities Airport (KTRI) ATIS' },
    { id:'tn_tri_tower', name:'TRI Tower', frequency_mhz:119.5, tone_type:'none', enabled:true, mode:'AM', priority:21, lat:36.475209, lon:-82.407415, address:'Tri-Cities Airport (KTRI) Tower' },
    { id:'tn_tri_ground', name:'TRI Ground', frequency_mhz:121.7, tone_type:'none', enabled:true, mode:'AM', priority:22, lat:36.473700, lon:-82.407415, address:'Tri-Cities Airport (KTRI) Ground' },
    { id:'tn_tri_approach', name:'TRI Approach', frequency_mhz:134.425, tone_type:'none', enabled:true, mode:'AM', priority:23, lat:36.476700, lon:-82.405700, address:'Tri-Cities Airport (KTRI) Approach 047-227' },
    { id:'tn_0a9_ctaf', name:'0A9 CTAF', frequency_mhz:123.0, tone_type:'none', enabled:true, mode:'AM', priority:24, lat:36.371558, lon:-82.172724, address:'William B Greene Jr Regional (0A9) CTAF/UNICOM' },
    { id:'tn_0a9_awos', name:'0A9 AWOS', frequency_mhz:135.675, tone_type:'none', enabled:true, mode:'AM', priority:25, lat:36.372800, lon:-82.171200, address:'William B Greene Jr Regional (0A9) AWOS-3PT' },
  ]);
  $('addServer').onclick = () => { cfg.servers = cfg.servers || []; cfg.servers.push({ id: 'primary', port: 5000, feeds: [] }); renderSetup(); queueSave(); };
  $('addSystem').onclick = () => { cfg.systems = cfg.systems || []; cfg.systems.push({ protocol: 'dmr', kind: 'conventional' }); renderSetup(); queueSave(); };
  $('addDigRoute').onclick = () => { cfg.digital = cfg.digital || { routes: [] }; cfg.digital.routes = cfg.digital.routes || []; cfg.digital.routes.push({}); renderSetup(); queueSave(); };
  $('confirmNo').onclick = () => closeConfirm();
  $('confirmYes').onclick = () => {
    const action = confirmAction;
    closeConfirm();
    if (action) action();
  };
  $('confirmModal').addEventListener('click', (e) => { if (e.target.id === 'confirmModal') closeConfirm(); });
  document.body.addEventListener('click', (e) => {
    const t = e.target;
    if (t.dataset.rmCh != null) {
      const i = Number(t.dataset.rmCh);
      const ch = (cfg.channels || [])[i];
      const name = (ch && (ch.name || ch.id)) || 'this channel';
      askConfirm('Remove channel?', `Remove ${name}?`, () => {
        cfg.channels.splice(i, 1);
        renderSetup();
        queueSave();
      });
    }
    if (t.dataset.rmSrv != null) { cfg.servers.splice(Number(t.dataset.rmSrv), 1); renderSetup(); queueSave(); }
    if (t.dataset.rmSys != null) { cfg.systems.splice(Number(t.dataset.rmSys), 1); renderSetup(); queueSave(); }
    if (t.dataset.rmRoute != null) { cfg.digital.routes.splice(Number(t.dataset.rmRoute), 1); renderSetup(); queueSave(); }
    if (t.dataset.addFeed != null) {
      const i = Number(t.dataset.addFeed);
      cfg.servers[i].feeds = cfg.servers[i].feeds || [];
      cfg.servers[i].feeds.push({ channel_id: (cfg.channels[0] && cfg.channels[0].id) || '' });
      renderSetup();
      queueSave();
    }
  });
  $('saveCfg').onclick = () => queueSave($('saveCfg'));
  $('discardCfg').onclick = () => loadConfig();
  $('uploadCfg').onchange = async (e) => {
    const file = e.target.files && e.target.files[0];
    if (!file) return;
    const text = await file.text();
    await api('/api/config/upload', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: text });
    await loadConfig();
    await refresh();
  };
  $('pauseBtn').onclick = () => api('/api/pause', { method: 'POST' }).then(refresh);
  $('resumeBtn').onclick = () => api('/api/resume', { method: 'POST' }).then(refresh);
  const chk = $('checkUpdates');
  if (chk) {
    chk.onclick = () => {
      const status = $('aboutUpdateStatus');
      if (window.FeederApp && typeof window.FeederApp.checkUpdates === 'function') {
        if (status) status.textContent = 'Checking for updates…';
        window.FeederApp.checkUpdates();
      } else if (status) {
        status.textContent = 'Update check works in the on-device app console (FeederApp bridge). Open the phone UI or use the app menu.';
      }
    };
  }
}

function initialView() {
  const hash = (location.hash || '').replace(/^#/, '').toLowerCase();
  if (hash === 'about' || hash === 'setup' || hash === 'live' || hash === 'dashboard') return hash;
  const q = new URLSearchParams(location.search).get('view');
  if (q === 'about' || q === 'setup' || q === 'live' || q === 'dashboard') return q;
  const saved = localStorage.getItem(VIEW_KEY);
  if (saved === 'about' || saved === 'setup' || saved === 'live' || saved === 'dashboard') return saved;
  return 'live';
}

async function boot() {
  wire();
  window.addEventListener('resize', () => {
    // Re-paint from last status on next refresh; force a quick redraw if Live is visible.
    if (!$('viewLive').classList.contains('hide')) refresh().catch(() => {});
  });
  setView(initialView());
  await loadConfig();
  await refresh();
  timer = setInterval(refresh, 2000);
}

boot().catch((e) => console.error(e));
