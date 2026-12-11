const VIEW_KEY = 'mrsf_view';
let cfg = null;
let lastStatus = null;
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
  const appLog = $('appLog');
  if (appLog) {
    const rows = (st.system && st.system.app_log) || [];
    appLog.textContent = rows.length
      ? rows.slice().reverse().map((e) => {
          const t = e.at ? new Date(e.at).toLocaleTimeString() : '';
          return `${t}  ${e.source || ''}  ${e.message || ''}\n  fix: ${e.hint || ''}`;
        }).join('\n')
      : 'No app errors yet.';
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
      '<th class="mesh">Mesh</th><th class="qual">Quality</th><th class="traf">Traffic</th><th class="st">State</th>' +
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
  const chans = (st.channels || []).slice().sort((a, b) => {
    const pa = priorityOf(a.id);
    const pb = priorityOf(b.id);
    if (pa !== pb) return pa - pb;
    return String(a.name || '').localeCompare(String(b.name || ''));
  });
  chans.forEach((c) => {
    c.session_online = onlineByCh[c.id] || (audioById[c.id] && audioById[c.id].session_online);
    if (audioById[c.id]) {
      c.frames_sent = audioById[c.id].frames_sent;
      c.last_sent_age_ms = audioById[c.id].last_sent_age_ms;
    }
  });
  renderChannels(chans);
}

let editMeta = null;
let channelDragging = false;

function summaryCard(title, sub, kind, index) {
  return `<div class="setup-card"><div><b>${esc(title || 'Untitled')}</b><em>${esc(sub || '')}</em></div>` +
    `<button type="button" class="s" data-edit="${esc(kind)}" data-i="${index}">Edit</button></div>`;
}

function channelCard(c, index) {
  return `<div class="setup-card ch-card" data-ch-id="${esc(c.id)}">` +
    `<span class="drag" draggable="true" title="Drag to set priority" aria-hidden="true">⋮⋮</span>` +
    `<div class="ch-card-body"><b>${esc(c.name || 'Channel')}</b><em>${esc(channelSummary(c))}</em></div>` +
    `<button type="button" class="icon-btn" data-edit="channel" data-i="${index}" aria-label="Edit channel">` +
    `<svg viewBox="0 0 24 24" width="16" height="16" aria-hidden="true"><path fill="currentColor" d="M3 17.25V21h3.75L17.8 9.94l-3.75-3.75L3 17.25zM20.7 7.04a1 1 0 0 0 0-1.41l-2.34-2.34a1 1 0 0 0-1.41 0l-1.83 1.83 3.75 3.75 1.83-1.83z"/></svg>` +
    `</button></div>`;
}

function bindChannelDrag(root) {
  if (!root) return;
  let dragId = '';
  root.querySelectorAll('.ch-card').forEach((card) => {
    const handle = card.querySelector('.drag');
    if (!handle) return;
    handle.addEventListener('dragstart', (e) => {
      dragId = card.dataset.chId || '';
      channelDragging = true;
      e.dataTransfer.effectAllowed = 'move';
      try { e.dataTransfer.setData('text/plain', dragId); } catch (_) {}
    });
    handle.addEventListener('dragend', () => { channelDragging = false; card.classList.remove('drag-over'); });
    card.addEventListener('dragover', (e) => { e.preventDefault(); card.classList.add('drag-over'); });
    card.addEventListener('dragleave', () => card.classList.remove('drag-over'));
    card.addEventListener('drop', (e) => {
      e.preventDefault();
      card.classList.remove('drag-over');
      channelDragging = false;
      const target = card.dataset.chId || '';
      if (!dragId || dragId === target) return;
      const list = (cfg.channels || []).slice().sort(byPriority);
      const from = list.findIndex((c) => c.id === dragId);
      const to = list.findIndex((c) => c.id === target);
      if (from < 0 || to < 0) return;
      const moved = list.splice(from, 1)[0];
      list.splice(to, 0, moved);
      list.forEach((c, i) => { c.priority = i + 1; });
      cfg.channels = list;
      renderSetup();
      setDirty(true);
    });
  });
}

function fl(label, inner, wide) {
  return `<label class="fl${wide ? ' full' : ''}"><span>${label}</span>${inner}</label>`;
}

function channelFreqsOf(c) {
  if (!c || !c.digital) {
    const mhz = Number(c && c.frequency_mhz);
    return mhz > 0 ? [mhz] : [];
  }
  const sys = ((cfg && cfg.systems) || []).find((s) => s.id === c.system_id);
  const listed = ((sys && sys.frequencies_mhz) || []).filter((f) => f > 0);
  if (listed.length) return listed;
  const mhz = Number(c.frequency_mhz);
  return mhz > 0 ? [mhz] : [];
}

function priorityOf(id) {
  const row = ((cfg && cfg.channels) || []).find((c) => c.id === id);
  const n = row ? Number(row.priority) : 0;
  return Number.isFinite(n) ? n : 0;
}

function byPriority(a, b) {
  const d = priorityOf(a.id) - priorityOf(b.id);
  if (d) return d;
  return String(a.name || '').localeCompare(String(b.name || ''));
}

function liveStickName(c) {
  const live = ((lastStatus && lastStatus.channels) || []).find((x) => x.id === c.id);
  const rxId = live && live.receiver_id;
  if (rxId) {
    const rx = ((lastStatus && lastStatus.receivers) || []).find((r) => r.id === rxId);
    if (rx && (rx.label || rx.id)) return rx.label || rx.id;
  }
  if (c.stick_serial) {
    const rec = ((cfg && cfg.receivers) || []).find((r) => String(r.serial || '') === String(c.stick_serial));
    if (rec) return rec.label || rec.serial;
    return c.stick_serial;
  }
  return '';
}

function channelSummary(c) {
  const freqs = channelFreqsOf(c);
  const bits = [];
  if (freqs.length) bits.push(freqs.map((f) => Number(f).toFixed(4)).join(' / '));
  bits.push(c.digital ? 'DMR' : (c.mode || 'NFM'));
  if (!c.digital && c.tone_type === 'ctcss' && c.tone_hz) bits.push('CTCSS ' + c.tone_hz);
  else if (!c.digital && c.tone_type === 'dcs') bits.push('DCS ' + (c.dcs_code || ''));
  else if (!c.digital) bits.push('CSQ');
  if (c.talkgroup) bits.push('TG ' + c.talkgroup);
  const stick = liveStickName(c);
  bits.push(stick || 'Auto');
  if (c.enabled === false) bits.push('disabled');
  return bits.join(' · ');
}

function channelForm(c) {
  c = c || {};
  const sticks = stickChoices();
  const stickOpts = sticks.map((s) =>
    `<option value="${esc(s.serial)}" ${String(c.stick_serial || '') === s.serial ? 'selected' : ''}>${esc(s.label)}</option>`
  ).join('');
  return `<label class="fl ch-name"><span>Name</span><input data-f="name" value="${esc(c.name || '')}" placeholder="Dispatch"></label>
    <div class="g">
    ${fl('ID', `<input data-f="id" value="${esc(c.id || '')}" placeholder="dispatch">`)}
    ${fl('MHz', `<input data-f="frequency_mhz" type="number" step="0.0001" value="${c.frequency_mhz ?? ''}" placeholder="154.000">`)}
    ${fl('Mode', `<select data-f="mode">
      <option value="NFM" ${(c.mode || 'NFM') === 'NFM' ? 'selected' : ''}>NFM</option>
      <option value="AM" ${c.mode === 'AM' ? 'selected' : ''}>AM</option>
    </select>`)}
    ${fl('Tone', `<select data-f="tone_type">
      <option value="none" ${(c.tone_type || 'none') === 'none' ? 'selected' : ''}>CSQ</option>
      <option value="ctcss" ${c.tone_type === 'ctcss' ? 'selected' : ''}>CTCSS</option>
      <option value="dcs" ${c.tone_type === 'dcs' ? 'selected' : ''}>DCS</option>
    </select>`)}
    ${fl('Tone Hz', `<input data-f="tone_hz" type="number" step="0.1" value="${c.tone_hz ?? ''}">`)}
    ${fl('DCS', `<input data-f="dcs_code" value="${esc(c.dcs_code || '')}">`)}
    ${fl('Talkgroup', `<input data-f="talkgroup" value="${esc(c.talkgroup || '')}">`)}
    ${fl('System', `<input data-f="system_id" value="${esc(c.system_id || '')}">`)}
    ${fl('Priority', `<input data-f="priority" type="number" value="${c.priority ?? 50}">`)}
    ${fl('Stick', `<select data-f="stick_serial">${stickOpts}</select>`, true)}
    </div>
    <p class="stick-fit"></p>
    <div class="row">
      <label class="sw"><input type="checkbox" data-f="enabled" ${c.enabled !== false ? 'checked' : ''}><i></i>Enabled</label>
      <label class="sw"><input type="checkbox" data-f="digital" ${c.digital ? 'checked' : ''}><i></i>Digital</label>
    </div>`;
}

function stickChoices() {
  const rows = [{ serial: '', label: 'Auto — planner may move this' }];
  const seen = {};
  ((cfg && cfg.receivers) || []).forEach((r) => {
    const serial = String(r.serial || '').trim();
    if (!serial || seen[serial]) return;
    seen[serial] = true;
    const locked = r.locked && r.center_mhz ? (' · ' + Number(r.center_mhz).toFixed(3) + ' MHz') : '';
    rows.push({ serial, label: (r.label || serial) + locked });
  });
  const usb = (lastStatus && lastStatus.usb) || [];
  usb.forEach((u) => {
    const serial = String(u.serial || '').trim();
    if (!serial || seen[serial]) return;
    seen[serial] = true;
    rows.push({ serial, label: (u.name || 'Stick') + ' · ' + serial });
  });
  return rows;
}

const STICK_PROFILES = {
  rtlsdr: { span: 2.0, edge: 0.05, dc: 0.025, name: 'RTL-SDR' },
  airspy_mini: { span: 4.8, edge: 0.05, dc: 0.025, name: 'Airspy Mini' },
  airspy_r2: { span: 8.0, edge: 0.05, dc: 0.025, name: 'Airspy R2' },
};

function stickProfile(serial) {
  const rec = ((cfg && cfg.receivers) || []).find((r) => String(r.serial || '') === serial);
  const usb = ((lastStatus && lastStatus.usb) || []).find((u) => String(u.serial || '') === serial);
  const key = String((rec && rec.profile) || (usb && usb.profile) || 'rtlsdr').toLowerCase();
  if (key.indexOf('r2') >= 0) return STICK_PROFILES.airspy_r2;
  if (key.indexOf('airspy') >= 0) return STICK_PROFILES.airspy_mini;
  return STICK_PROFILES.rtlsdr;
}

function freqFitsStick(profile, center, freq) {
  const half = profile.span / 2;
  if (freq < center - half + profile.edge || freq > center + half - profile.edge) return false;
  if (Math.abs(freq - center) < profile.dc) return false;
  return true;
}

function centerFor(profile, freqs) {
  if (!freqs.length) return null;
  const mid = (Math.min.apply(null, freqs) + Math.max.apply(null, freqs)) / 2;
  if (freqs.every((f) => freqFitsStick(profile, mid, f))) return mid;
  const half = profile.span / 2;
  const lo = Math.min.apply(null, freqs) - half + profile.edge;
  const hi = Math.max.apply(null, freqs) + half - profile.edge;
  if (lo > hi) return null;
  for (let i = 0; i <= 200; i++) {
    const c = lo + (hi - lo) * i / 200;
    if (freqs.every((f) => freqFitsStick(profile, c, f))) return c;
  }
  return null;
}

function channelFreqsFromCard(card) {
  const digital = !!(card.querySelector('[data-f="digital"]') || {}).checked;
  const mhz = Number((card.querySelector('[data-f="frequency_mhz"]') || {}).value);
  if (!digital) return mhz > 0 ? [mhz] : [];
  const sysId = String((card.querySelector('[data-f="system_id"]') || {}).value || '').trim();
  const sys = ((cfg && cfg.systems) || []).find((s) => s.id === sysId);
  const listed = ((sys && sys.frequencies_mhz) || []).filter((f) => f > 0);
  if (listed.length) return listed;
  return mhz > 0 ? [mhz] : [];
}

function paintChannelCard(card) {
  const name = ((card.querySelector('[data-f="name"]') || {}).value || '').trim() || 'Channel';
  const sub = card.querySelector('.ch-sub');
  const fitEl = card.querySelector('.stick-fit');
  const freqs = channelFreqsFromCard(card);
  const tone = (card.querySelector('[data-f="tone_type"]') || {}).value || 'none';
  const toneHz = (card.querySelector('[data-f="tone_hz"]') || {}).value || '';
  const tg = ((card.querySelector('[data-f="talkgroup"]') || {}).value || '').trim();
  const digital = !!(card.querySelector('[data-f="digital"]') || {}).checked;
  const bits = [];
  if (freqs.length) bits.push(freqs.map((f) => Number(f).toFixed(4)).join(' / '));
  bits.push(digital ? 'DMR' : ((card.querySelector('[data-f="mode"]') || {}).value || 'NFM'));
  if (!digital && tone === 'ctcss' && toneHz) bits.push('CTCSS ' + toneHz);
  else if (!digital && tone === 'dcs') bits.push('DCS');
  else if (!digital) bits.push('CSQ');
  if (tg) bits.push('TG ' + tg);
  if (sub) sub.textContent = bits.join(' · ');
  if (!fitEl) return;
  const serial = (card.querySelector('[data-f="stick_serial"]') || {}).value || '';
  if (!serial) {
    fitEl.textContent = 'Auto. The planner puts this on a stick that can hold the frequency.';
    fitEl.className = 'stick-fit';
    return;
  }
  const choice = stickChoices().find((s) => s.serial === serial);
  const label = choice ? choice.label.split(' · ')[0] : serial;
  const rec = ((cfg && cfg.receivers) || []).find((r) => String(r.serial || '') === serial);
  const profile = stickProfile(serial);
  if (!freqs.length) {
    fitEl.textContent = 'Add a frequency to see if it fits ' + label + '.';
    fitEl.className = 'stick-fit';
    return;
  }
  const locked = rec && rec.locked && rec.center_mhz > 0 ? Number(rec.center_mhz) : null;
  const center = locked != null ? locked : centerFor(profile, freqs);
  const bad = center == null ? freqs : freqs.filter((f) => !freqFitsStick(profile, center, f));
  if (bad.length) {
    fitEl.textContent = 'Out of bounds. ' + bad.map((f) => Number(f).toFixed(4)).join(', ') +
      ' does not fit ' + label + ' (' + profile.name + ', ' + profile.span.toFixed(1) + ' MHz window' +
      (center != null ? ' at ' + center.toFixed(3) : '') + ').';
    fitEl.className = 'stick-fit bad';
  } else {
    fitEl.textContent = 'Fits on ' + label + ' at ' + center.toFixed(3) + ' MHz.';
    fitEl.className = 'stick-fit ok';
  }
}

function paintChannelCards() {
  const root = $('editBody');
  if (root && root.querySelector('[data-f="stick_serial"]')) paintChannelCard(root);
}

function readFields(root) {
  const g = (n) => root.querySelector(`[data-f="${n}"]`);
  const read = (n) => { const el = g(n); return el ? el.value : ''; };
  return { g, read };
}

function readChannelForm(prev) {
  const { g, read } = readFields($('editBody'));
  let id = read('id').trim();
  const name = read('name').trim() || 'Channel';
  if (!id) id = name.toLowerCase().replace(/[^a-z0-9]+/g, '_').replace(/^_|_$/g, '') || ('ch_' + Date.now());
  const mhzRaw = read('frequency_mhz').trim();
  return {
    ...(prev || {}),
    id, name,
    frequency_mhz: mhzRaw === '' ? NaN : Number(mhzRaw),
    tone_type: read('tone_type') || 'none',
    tone_hz: read('tone_hz').trim() === '' ? 0 : Number(read('tone_hz')),
    dcs_code: read('dcs_code'),
    talkgroup: read('talkgroup'),
    system_id: read('system_id'),
    priority: Number(read('priority') || 50),
    enabled: !!(g('enabled') && g('enabled').checked),
    digital: !!(g('digital') && g('digital').checked),
    mode: read('mode') || 'NFM',
    stick_serial: read('stick_serial') || '',
  };
}

function receiverSummary(r, present) {
  const bits = [r.serial || 'no serial', r.profile || 'rtlsdr'];
  if (r.center_mhz) bits.push(Number(r.center_mhz).toFixed(3) + ' MHz');
  if (r.role) bits.push(r.role);
  bits.push(present ? 'attached' : 'not attached');
  return bits.join(' · ');
}

function receiverForm(r) {
  r = r || {};
  const profile = r.profile || 'rtlsdr';
  const opt = (v, label) => `<option value="${v}" ${profile === v ? 'selected' : ''}>${label}</option>`;
  return `<div class="g">
    ${fl('Name', `<input data-f="label" value="${esc(r.label || '')}" placeholder="City DMR">`)}
    ${fl('Serial', `<input data-f="serial" value="${esc(r.serial || '')}" placeholder="USB serial">`)}
    ${fl('Profile', `<select data-f="profile">${opt('rtlsdr', 'RTL-SDR')}${opt('airspy_mini', 'Airspy Mini')}${opt('airspy_r2', 'Airspy R2')}</select>`)}
    ${fl('Role', `<input data-f="role" value="${esc(r.role || '')}" placeholder="dmr">`)}
    ${fl('Center MHz', `<input data-f="center_mhz" type="number" step="0.0001" value="${r.center_mhz ?? ''}">`)}
    ${fl('Gain', `<input data-f="gain" type="number" step="0.1" value="${r.gain ?? 32.8}">`)}
    ${fl('PPM', `<input data-f="ppm" type="number" step="0.1" value="${r.ppm ?? 0}">`)}
  </div>
  <div class="row"><label class="sw"><input type="checkbox" data-f="locked" ${r.locked ? 'checked' : ''}><i></i>Lock center frequency</label></div>`;
}

function readReceiverForm(prev) {
  const { g, read } = readFields($('editBody'));
  const center = read('center_mhz').trim();
  return {
    ...(prev || {}),
    label: read('label').trim(),
    serial: read('serial').trim(),
    profile: read('profile') || 'rtlsdr',
    role: read('role').trim(),
    center_mhz: center === '' ? 0 : Number(center),
    gain: Number(read('gain') || 32.8),
    ppm: Number(read('ppm') || 0),
    locked: !!(g('locked') && g('locked').checked),
  };
}

function systemSummary(s) {
  const freqs = (s.frequencies_mhz || []).map((f) => Number(f).toFixed(4)).join(', ');
  return [s.id, s.protocol || 'dmr', s.kind || 'conventional', freqs].filter(Boolean).join(' · ');
}

function systemForm(s) {
  s = s || {};
  return `<div class="g">
    ${fl('ID', `<input data-f="id" value="${esc(s.id || '')}">`)}
    ${fl('Name', `<input data-f="name" value="${esc(s.name || '')}">`)}
    ${fl('Protocol', `<select data-f="protocol"><option value="dmr" ${s.protocol !== 'p25' ? 'selected' : ''}>DMR</option><option value="p25" ${s.protocol === 'p25' ? 'selected' : ''}>P25</option></select>`)}
    ${fl('Kind', `<select data-f="kind"><option value="conventional" ${s.kind !== 'trunked' ? 'selected' : ''}>Conventional</option><option value="trunked" ${s.kind === 'trunked' ? 'selected' : ''}>Trunked</option></select>`)}
    ${fl('Frequencies MHz', `<input data-f="freqs" value="${esc((s.frequencies_mhz || []).join(', '))}">`, true)}
    ${fl('Control MHz', `<input data-f="control" value="${esc((s.control_mhz || []).join(', '))}">`, true)}
  </div>`;
}

function readSystemForm() {
  const { read } = readFields($('editBody'));
  const split = (s) => (s || '').split(',').map((x) => Number(x.trim())).filter((n) => n > 0);
  return {
    id: read('id').trim(),
    name: read('name').trim(),
    protocol: read('protocol') || 'dmr',
    kind: read('kind') || 'conventional',
    frequencies_mhz: split(read('freqs')),
    control_mhz: split(read('control')),
  };
}

function routeSummary(r) {
  return ['TG ' + (r.talkgroup || '—'), r.channel_id || 'no channel', r.label || ''].filter(Boolean).join(' · ');
}

function routeForm(r) {
  r = r || {};
  return `<div class="g">
    ${fl('Talkgroup', `<input data-f="talkgroup" value="${esc(r.talkgroup || '')}">`)}
    ${fl('Channel ID', `<input data-f="channel_id" value="${esc(r.channel_id || '')}">`)}
    ${fl('Label', `<input data-f="label" value="${esc(r.label || '')}">`)}
  </div>`;
}

function readRouteForm() {
  const { read } = readFields($('editBody'));
  return { talkgroup: read('talkgroup').trim(), channel_id: read('channel_id').trim(), label: read('label').trim() };
}

function serverSummary(s) {
  const n = (s.feeds || []).length;
  return [(s.host || 'no host') + ':' + (s.port || 5000), n + ' feed' + (n === 1 ? '' : 's'), s.agency || ''].filter(Boolean).join(' · ');
}

function feedRow(si, fi, f) {
  f = f || {};
  const opts = (cfg.channels || []).map((c) =>
    `<option value="${esc(c.id)}" ${c.id === f.channel_id ? 'selected' : ''}>${esc(c.name || c.id)}</option>`
  ).join('');
  return `<div class="chn" data-fi="${fi}"><div class="g">
    ${fl('Channel', `<select data-ff="channel_id">${opts}</select>`)}
    ${fl('LMR username', `<input data-ff="lmr_username" value="${esc(f.lmr_username || '')}">`)}
    ${fl('LMR password', `<input data-ff="lmr_password" type="password" placeholder="unchanged if blank">`)}
    ${fl('Zello user', `<input data-ff="zello_username" value="${esc(f.zello_username || '')}">`)}
    ${fl('Zello password', `<input data-ff="zello_password" type="password" placeholder="unchanged if blank">`)}
    ${fl('Zello mesh ch', `<input data-ff="zello_mesh_channel" type="number" value="${f.zello_mesh_channel || ''}" placeholder="150-199">`)}
  </div></div>`;
}

function serverForm(s) {
  s = s || {};
  const feeds = (s.feeds || []).map((f, j) => feedRow(0, j, f)).join('');
  return `<div class="g">
    ${fl('ID', `<input data-f="id" value="${esc(s.id || '')}" placeholder="primary">`)}
    ${fl('Host', `<input data-f="host" value="${esc(s.host || '')}" placeholder="meshrelay.example.com">`)}
    ${fl('UDP port', `<input data-f="port" type="number" value="${s.port || 5000}">`)}
    ${fl('Agency ID', `<input data-f="agency" value="${esc(s.agency || '')}">`)}
  </div><h3>Feeds</h3>${feeds || '<p class="hint">No feeds yet.</p>'}
  <div class="row"><button type="button" class="s" id="draftAddFeed">Add feed</button></div>`;
}

function readServerForm(prev) {
  const root = $('editBody');
  const { read } = readFields(root);
  const feeds = [...root.querySelectorAll('[data-fi]')].map((fr, j) => {
    const f = (n) => fr.querySelector(`[data-ff="${n}"]`);
    const fv = (n) => { const el = f(n); return el ? el.value : ''; };
    const old = (prev && prev.feeds && prev.feeds[j]) || {};
    return {
      channel_id: fv('channel_id'),
      lmr_username: fv('lmr_username'),
      lmr_password: fv('lmr_password') || old.lmr_password || '',
      zello_username: fv('zello_username'),
      zello_password: fv('zello_password') || old.zello_password || '',
      zello_mesh_channel: Number(fv('zello_mesh_channel') || 0),
    };
  });
  return {
    ...(prev || {}),
    id: read('id').trim() || 'primary',
    host: read('host').trim(),
    port: Number(read('port') || 5000),
    agency: read('agency').trim(),
    enabled: true,
    feeds,
  };
}

function takSummary() {
  const t = (cfg && cfg.tak) || {};
  if (!t.enabled) return 'Off';
  return [t.host || 'no host', t.port || 8089, t.callsign || ''].filter(Boolean).join(' · ');
}

function takForm() {
  const t = (cfg && cfg.tak) || {};
  return `<div class="row"><label class="sw"><input type="checkbox" data-f="enabled" ${t.enabled ? 'checked' : ''}><i></i>Enable TAK GPS</label></div>
    <div class="g">
    ${fl('Host', `<input data-f="host" value="${esc(t.host || '')}" placeholder="tak.example.org">`)}
    ${fl('CoT TLS port', `<input data-f="port" type="number" value="${t.port || 8089}">`)}
    ${fl('Callsign prefix', `<input data-f="callsign" value="${esc(t.callsign || '')}" placeholder="UNIT">`)}
    ${fl('Allowlist radio IDs', `<input data-f="allowlist" value="${esc((t.allowlist || []).join(', '))}" placeholder="1234567, 7654321">`, true)}
    </div>`;
}

function readTakForm() {
  const { g, read } = readFields($('editBody'));
  const prev = (cfg && cfg.tak) || {};
  return {
    ...prev,
    enabled: !!(g('enabled') && g('enabled').checked),
    host: read('host').trim(),
    port: Number(read('port') || 8089),
    callsign: read('callsign').trim(),
    allowlist: read('allowlist').split(',').map((s) => s.trim()).filter(Boolean),
  };
}

function settingsSummary() {
  return [
    cfg.ui_title || 'Mesh Relay Feeder',
    cfg.status_listen || '0.0.0.0:8820',
    (cfg.opus_hz || 16000) + ' Hz',
  ].join(' · ');
}

function settingsForm() {
  const opus = String(cfg.opus_hz || 16000);
  return `<div class="g">
    ${fl('Name', `<input data-f="ui_title" maxlength="80" value="${esc(cfg.ui_title || '')}" placeholder="Mesh Relay Feeder">`, true)}
    ${fl('Listen address', `<input data-f="status_listen" value="${esc(cfg.status_listen || '0.0.0.0:8820')}">`)}
    ${fl('Opus Hz', `<select data-f="opus_hz"><option ${opus === '16000' ? 'selected' : ''}>16000</option><option ${opus === '32000' ? 'selected' : ''}>32000</option></select>`)}
    ${fl('Pre-roll ms', `<input data-f="preroll_ms" type="number" value="${cfg.preroll_ms || 400}">`)}
    ${fl('Hang ms', `<input data-f="hang_ms" type="number" value="${cfg.hang_ms || 800}">`)}
  </div>`;
}

function readSettingsForm() {
  const { read } = readFields($('editBody'));
  cfg.ui_title = read('ui_title');
  cfg.status_listen = read('status_listen') || '0.0.0.0:8820';
  cfg.opus_hz = Number(read('opus_hz') || 16000);
  cfg.preroll_ms = Number(read('preroll_ms') || 400);
  cfg.hang_ms = Number(read('hang_ms') || 800);
}

function showEditError(msg) {
  const el = $('editError');
  if (!el) return;
  el.textContent = msg || '';
  el.classList.toggle('hide', !msg);
}

function openEdit(kind, index, isNew, draft) {
  editMeta = { kind, index, isNew: !!isNew, draft: draft || null };
  let title = 'Edit';
  let html = '';
  let removable = !isNew;
  if (kind === 'channel') {
    const c = isNew ? { enabled: true, tone_type: 'none', mode: 'NFM', priority: 50 } : (cfg.channels || [])[index];
    editMeta.draft = c;
    title = isNew ? 'Add channel' : (c.name || 'Channel');
    html = channelForm(c);
  } else if (kind === 'receiver' || kind === 'usb') {
    const r = draft || (isNew ? { profile: 'rtlsdr', gain: 32.8, ppm: 0 } : (cfg.receivers || [])[index]);
    editMeta.draft = r;
    editMeta.kind = 'receiver';
    editMeta.isNew = isNew || kind === 'usb';
    title = editMeta.isNew ? 'Add receiver' : (r.label || 'Receiver');
    html = receiverForm(r);
    removable = !editMeta.isNew;
  } else if (kind === 'system') {
    const s = isNew ? { protocol: 'dmr', kind: 'conventional' } : (cfg.systems || [])[index];
    editMeta.draft = s;
    title = isNew ? 'Add system' : (s.name || s.id || 'System');
    html = systemForm(s);
  } else if (kind === 'route') {
    const r = isNew ? {} : ((cfg.digital && cfg.digital.routes) || [])[index];
    editMeta.draft = r;
    title = isNew ? 'Add route' : ('TG ' + (r.talkgroup || ''));
    html = routeForm(r);
  } else if (kind === 'server') {
    const s = isNew ? { id: 'primary', port: 5000, feeds: [] } : (cfg.servers || [])[index];
    editMeta.draft = JSON.parse(JSON.stringify(s));
    title = isNew ? 'Add server' : (s.id || 'Server');
    html = serverForm(editMeta.draft);
  } else if (kind === 'tak') {
    title = 'TAK Server';
    html = takForm();
    removable = false;
  } else if (kind === 'settings') {
    title = 'System';
    html = settingsForm();
    removable = false;
  }
  $('editTitle').textContent = title;
  $('editBody').innerHTML = html;
  showEditError('');
  $('editRemove').classList.toggle('hide', !removable);
  $('editModal').classList.remove('hide');
  if (editMeta.kind === 'channel') paintChannelCard($('editBody'));
}

function closeEdit() {
  editMeta = null;
  $('editModal').classList.add('hide');
  $('editBody').innerHTML = '';
}

function saveEdit() {
  if (!editMeta) return;
  try {
    const { kind, index, isNew, draft } = editMeta;
    if (kind === 'channel') {
      const ch = readChannelForm(draft);
      const mhz = Number(ch.frequency_mhz);
      if (!Number.isFinite(mhz) || mhz <= 0) throw new Error('Enter a frequency in MHz.');
      ch.frequency_mhz = mhz;
      cfg.channels = cfg.channels || [];
      if (isNew) cfg.channels.push(ch);
      else cfg.channels[index] = ch;
    } else if (kind === 'receiver') {
      const r = readReceiverForm(draft);
      if (!r.serial) throw new Error('A receiver needs its USB serial.');
      if (!r.label) r.label = r.serial;
      cfg.receivers = cfg.receivers || [];
      const dup = cfg.receivers.findIndex((x, n) => x.serial === r.serial && (isNew || n !== index));
      if (dup >= 0) throw new Error('That serial is already configured.');
      if (isNew) cfg.receivers.push(r);
      else cfg.receivers[index] = r;
    } else if (kind === 'system') {
      const s = readSystemForm();
      if (!s.id) throw new Error('A system needs an ID.');
      cfg.systems = cfg.systems || [];
      if (isNew) cfg.systems.push(s);
      else cfg.systems[index] = s;
    } else if (kind === 'route') {
      const r = readRouteForm();
      if (!r.talkgroup || !r.channel_id) throw new Error('A route needs a talkgroup and a channel ID.');
      cfg.digital = cfg.digital || { enabled: true, routes: [] };
      cfg.digital.routes = cfg.digital.routes || [];
      if (isNew) cfg.digital.routes.push(r);
      else cfg.digital.routes[index] = r;
    } else if (kind === 'server') {
      const s = readServerForm(draft);
      if (!s.host) throw new Error('A server needs a host.');
      cfg.servers = cfg.servers || [];
      if (isNew) cfg.servers.push(s);
      else cfg.servers[index] = s;
    } else if (kind === 'tak') {
      cfg.tak = readTakForm();
    } else if (kind === 'settings') {
      readSettingsForm();
    }
    closeEdit();
    renderSetup();
    setDirty(true);
  } catch (e) {
    showEditError(e && e.message ? e.message : 'Check the fields');
  }
}

function removeEdit() {
  if (!editMeta || editMeta.isNew) {
    closeEdit();
    return;
  }
  const { kind, index } = editMeta;
  if (kind === 'channel') cfg.channels.splice(index, 1);
  else if (kind === 'receiver') cfg.receivers.splice(index, 1);
  else if (kind === 'system') cfg.systems.splice(index, 1);
  else if (kind === 'route') cfg.digital.routes.splice(index, 1);
  else if (kind === 'server') cfg.servers.splice(index, 1);
  closeEdit();
  renderSetup();
  setDirty(true);
}

function renderReceiverCards() {
  const el = $('rxInventory');
  if (!el) return;
  const configured = (cfg && cfg.receivers) || [];
  const usb = (lastStatus && lastStatus.usb) || [];
  const attached = new Set(usb.map((u) => String(u.serial || '').trim()).filter(Boolean));
  const html = [];
  configured.forEach((r, i) => {
    const present = attached.has(String(r.serial || '').trim());
    html.push(summaryCard(r.label || r.serial || 'Receiver', receiverSummary(r, present), 'receiver', i));
  });
  usb.forEach((u) => {
    const ser = String(u.serial || '').trim();
    if (!ser || configured.some((r) => String(r.serial || '').trim() === ser)) return;
    html.push(`<div class="setup-card"><div><b>${esc(u.name || 'USB stick')}</b><em>${esc(ser)} · not named yet</em></div>` +
      `<button type="button" class="s" data-edit="usb" data-serial="${esc(ser)}" data-profile="${esc(u.profile || 'rtlsdr')}">Edit</button></div>`);
  });
  el.innerHTML = html.join('') || '<p class="hint">Plug in a stick or add a receiver.</p>';
  if ($('s_rx')) $('s_rx').textContent = configured.length + ' configured';
}

function renderSetup() {
  if (!cfg) return;
  const ordered = (cfg.channels || []).map((c, i) => ({ c, i })).sort((a, b) => byPriority(a.c, b.c));
  $('chEditors').innerHTML = ordered.map(({ c, i }) => channelCard(c, i)).join('')
    || '<p class="hint">No channels yet.</p>';
  bindChannelDrag($('chEditors'));
  $('s_ch').textContent = (cfg.channels || []).length + ' channels';
  renderReceiverCards();
  $('sysEditors').innerHTML = (cfg.systems || []).map((s, i) => summaryCard(s.name || s.id, systemSummary(s), 'system', i)).join('')
    || '<p class="hint">No digital systems yet.</p>';
  $('s_sysdig').textContent = (cfg.systems || []).length + ' systems';
  $('srvEditors').innerHTML = (cfg.servers || []).map((s, i) => summaryCard(s.id || s.host || 'Server', serverSummary(s), 'server', i)).join('')
    || '<p class="hint">No servers yet.</p>';
  $('s_srv').textContent = (cfg.servers || []).length + ' servers';
  const routes = (cfg.digital && cfg.digital.routes) || [];
  $('digRoutes').innerHTML = routes.map((r, i) => summaryCard(r.label || ('TG ' + (r.talkgroup || '')), routeSummary(r), 'route', i)).join('')
    || '<p class="hint">No routes yet.</p>';
  $('takCard').innerHTML = summaryCard(cfg.tak && cfg.tak.enabled ? 'TAK on' : 'TAK off', takSummary(), 'tak', 0);
  $('sysCard').innerHTML = summaryCard('Feeder', settingsSummary(), 'settings', 0);
}

function normalizeChannel(ch) {
  const name = String((ch && ch.name) || '').trim() || 'Channel';
  let id = String((ch && ch.id) || '').trim();
  if (!id) id = name.toLowerCase().replace(/[^a-z0-9]+/g, '_').replace(/^_|_$/g, '') || ('ch_' + Date.now());
  const mhz = Number(ch.frequency_mhz);
  if (!Number.isFinite(mhz) || mhz <= 0) {
    throw new Error('Channel "' + name + '" needs a frequency in MHz');
  }
  const tone = Number(ch.tone_hz);
  return {
    ...ch,
    id,
    name,
    frequency_mhz: mhz,
    tone_hz: Number.isFinite(tone) ? tone : 0,
    tone_type: ch.tone_type || 'none',
    mode: ch.mode || 'NFM',
    stick_serial: ch.stick_serial || '',
    priority: Number(ch.priority || 50),
    enabled: ch.enabled !== false,
    digital: !!ch.digital,
  };
}

function collectConfig() {
  const channels = (cfg.channels || []).map(normalizeChannel);
  const tak = cfg.tak || {};
  return {
    ...cfg,
    ui_title: cfg.ui_title || '',
    status_listen: cfg.status_listen || '0.0.0.0:8820',
    console_password: '',
    opus_hz: Number(cfg.opus_hz || 16000),
    preroll_ms: Number(cfg.preroll_ms || 400),
    hang_ms: Number(cfg.hang_ms || 800),
    channels,
    servers: cfg.servers || [],
    systems: cfg.systems || [],
    receivers: cfg.receivers || [],
    digital: {
      enabled: !(cfg.digital && cfg.digital.enabled === false),
      routes: (cfg.digital && cfg.digital.routes) || [],
    },
    tak: {
      ...tak,
      enabled: !!tak.enabled,
      host: tak.host || '',
      port: Number(tak.port || 8089),
      callsign: tak.callsign || '',
      allowlist: tak.allowlist || [],
    },
  };
}


async function refresh() {
  const st = await api('/api/status');
  lastStatus = st;
  renderHeader(st);
  const live = !$('viewLive').classList.contains('hide');
  const dash = !$('viewDashboard').classList.contains('hide');
  const setup = !$('viewSetup').classList.contains('hide');
  const about = !$('viewAbout').classList.contains('hide');
  if (live) renderLive(st);
  if (dash) renderDashboard(st);
  if (setup && $('editModal').classList.contains('hide') && !channelDragging) renderSetup();
  if (about) fillAbout();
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
  $('editModal').addEventListener('input', () => {
    if (editMeta && editMeta.kind === 'channel') paintChannelCard($('editBody'));
  });
  $('editModal').addEventListener('change', () => {
    if (editMeta && editMeta.kind === 'channel') paintChannelCard($('editBody'));
  });
  $('editModal').addEventListener('click', (e) => {
    if (e.target.id === 'editModal') closeEdit();
    if (e.target.id === 'draftAddFeed' && editMeta && editMeta.kind === 'server') {
      const current = readServerForm(editMeta.draft);
      current.feeds = current.feeds || [];
      current.feeds.push({ channel_id: (cfg.channels[0] && cfg.channels[0].id) || '' });
      editMeta.draft = current;
      $('editBody').innerHTML = serverForm(current);
    }
  });
  $('editSave').onclick = () => saveEdit();
  $('editCancel').onclick = () => closeEdit();
  $('editRemove').onclick = () => removeEdit();
  $('addChannel').onclick = () => openEdit('channel', -1, true);
  $('addReceiver').onclick = () => openEdit('receiver', -1, true);
  $('addServer').onclick = () => openEdit('server', -1, true);
  $('addSystem').onclick = () => openEdit('system', -1, true);
  $('addDigRoute').onclick = () => openEdit('route', -1, true);
  $('confirmNo').onclick = () => closeConfirm();
  $('confirmYes').onclick = () => {
    const action = confirmAction;
    closeConfirm();
    if (action) action();
  };
  $('confirmModal').addEventListener('click', (e) => { if (e.target.id === 'confirmModal') closeConfirm(); });
  document.body.addEventListener('click', (e) => {
    const t = e.target.closest ? e.target.closest('[data-edit]') : null;
    if (!t || !t.dataset.edit) return;
    const kind = t.dataset.edit;
    if (kind === 'usb') {
      openEdit('usb', -1, true, {
        serial: t.dataset.serial || '',
        profile: t.dataset.profile || 'rtlsdr',
        gain: 32.8,
        ppm: 0,
        label: '',
      });
    } else {
      openEdit(kind, Number(t.dataset.i), false);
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
