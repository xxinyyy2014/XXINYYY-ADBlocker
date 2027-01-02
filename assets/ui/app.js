(function () {
  'use strict';

  var bridge = window.AndroidApp;
  var state = null;
  var activeTab = 'home';
  var pollBusy = false;
  var lockUntil = 0;
  var clearStatsArmed = false;
  var clearStatsTimer = 0;
  var clearLogsArmed = false;
  var clearLogsTimer = 0;
  var clearRuleLogsArmed = false;
  var clearRuleLogsTimer = 0;
  var logFilter = 'all';
  var logPollBusy = false;
  var lastBarsKey = '';
  var rankMode = 'today';
  var rangeMode = 'week';
  var historyCache = {};
  var lastHistoryTotal = -1;
  var modeModalOpen = false;
  var rootRecheckPending = false;
  var aboutOpen = false;
  var appUpdate = {
    checking: false,
    checked: false,
    available: false,
    current: '',
    latest: '',
    releaseUrl: '',
    apkUrl: '',
    notes: '',
    error: ''
  };
  var updateModalOpen = false;
  var REPO_URL = 'https://github.com/xxinyyy2014/XXINYYY-ADBlocker';
  var RELEASES_URL = REPO_URL + '/releases/latest';
  var NOTICE_URL = REPO_URL + '/blob/main/NOTICE.md';
  var DIRECT_APK_URL = RELEASES_URL + '/download/XXINYYY-ADBlocker.apk';

  var ACCENTS = [
    { id: 'green', name: '薄荷', hex: '#7BE0A4' },
    { id: 'teal', name: '青绿', hex: '#80D4CC' },
    { id: 'blue', name: '海蓝', hex: '#A8C7FA' },
    { id: 'purple', name: '长春花', hex: '#D0BCFF' },
    { id: 'orange', name: '杏橙', hex: '#FFB77C' },
    { id: 'red', name: '珊瑚', hex: '#FFB4AB' },
    { id: 'pink', name: '樱粉', hex: '#F4B8D0' }
  ];
  var AXIS_LABELS = {
    week: ['7 天前', '3 天前', '今天'],
    month: ['30 天前', '15 天前', '今天'],
    year: ['1 年前', '半年前', '今天']
  };

  var $ = function (id) { return document.getElementById(id); };
  var nf = new Intl.NumberFormat('en-US');

  function esc(value) {
    return String(value === undefined || value === null ? '' : value)
      .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
  }

  function fmt(value) {
    var n = Number(value);
    return isFinite(n) ? nf.format(n) : '—';
  }

  function showError(message) {
    var el = $('errorBanner');
    if (!message) { el.hidden = true; el.textContent = ''; return; }
    el.hidden = false;
    el.textContent = message;
  }

  /* ---------- theme ---------- */
  function hexToRgb(hex) {
    var h = String(hex || '').replace('#', '');
    if (h.length === 3) h = h[0] + h[0] + h[1] + h[1] + h[2] + h[2];
    if (!/^[0-9a-fA-F]{6}$/.test(h)) return { r: 123, g: 224, b: 164 };
    return { r: parseInt(h.slice(0, 2), 16), g: parseInt(h.slice(2, 4), 16), b: parseInt(h.slice(4, 6), 16) };
  }
  function rgbToHex(rgb) {
    function c(v) { return Math.max(0, Math.min(255, Math.round(v))).toString(16).padStart(2, '0'); }
    return '#' + c(rgb.r) + c(rgb.g) + c(rgb.b);
  }
  function mixRgb(a, b, amountB) {
    var t = Math.max(0, Math.min(1, amountB));
    return { r: a.r + (b.r - a.r) * t, g: a.g + (b.g - a.g) * t, b: a.b + (b.b - a.b) * t };
  }
  function mixHex(a, b, amountB) { return rgbToHex(mixRgb(hexToRgb(a), hexToRgb(b), amountB)); }
  function rgbaOf(hex, alpha) {
    var c = hexToRgb(hex);
    return 'rgba(' + Math.round(c.r) + ',' + Math.round(c.g) + ',' + Math.round(c.b) + ',' + alpha + ')';
  }
  function luminance(c) {
    function channel(v) {
      v = v / 255;
      return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
    }
    return 0.2126 * channel(c.r) + 0.7152 * channel(c.g) + 0.0722 * channel(c.b);
  }
  function contrast(hex1, hex2) {
    var a = luminance(hexToRgb(hex1)), b = luminance(hexToRgb(hex2));
    var hi = Math.max(a, b), lo = Math.min(a, b);
    return (hi + 0.05) / (lo + 0.05);
  }
  function darkenForContrast(hex, target, minRatio) {
    var c = hexToRgb(hex);
    for (var i = 0; i < 60; i++) {
      if (contrast(rgbToHex(c), target) >= minRatio) break;
      c = mixRgb(c, { r: 0, g: 0, b: 0 }, 0.06);
    }
    return rgbToHex(c);
  }
  function effectiveDark(theme) {
    var mode = theme && theme.mode ? theme.mode : 'auto';
    return mode === 'dark' || (mode === 'auto' && !!(theme && theme.systemDark));
  }
  function accentHex(theme) {
    if (!theme) return '#7BE0A4';
    if (theme.accent === 'system') {
      return theme.systemAccent && /^#[0-9a-fA-F]{6}$/.test(theme.systemAccent) ? theme.systemAccent : '#7BE0A4';
    }
    for (var i = 0; i < ACCENTS.length; i++) {
      if (ACCENTS[i].id === theme.accent) return ACCENTS[i].hex;
    }
    return '#7BE0A4';
  }
  function applyTheme() {
    if (!state || !state.theme) return;
    var t = state.theme;
    var dark = effectiveDark(t);
    var amoled = dark && !!t.amoled;
    var root = document.documentElement;
    root.dataset.theme = dark ? 'dark' : 'light';
    root.dataset.amoled = amoled ? 'true' : 'false';
    root.style.colorScheme = dark ? 'dark' : 'light';

    var accent = accentHex(t);
    var primary, onPrimary, primaryContainer, onPrimaryContainer, secondaryContainer, onSecondaryContainer;
    var heroStart, heroMid, heroEnd, heroGlow, heroBorder, accentGlow, primaryGlow, chartEnd, divider;
    var bg, bg2, surface, surfaceContainer, surfaceContainerHigh, surfaceContainerHighest;
    var outline, outlineVariant;

    if (dark) {
      primary = accent;
      onPrimary = luminance(hexToRgb(accent)) > 0.42 ? '#000000' : '#FFFFFF';
      primaryContainer = mixHex(accent, amoled ? '#000000' : '#0e1512', amoled ? 0.82 : 0.78);
      onPrimaryContainer = mixHex(accent, '#ffffff', 0.30);
      secondaryContainer = mixHex(accent, amoled ? '#000000' : '#0e1512', 0.86);
      onSecondaryContainer = mixHex(accent, '#ffffff', 0.55);
      heroStart = amoled ? '#000000' : mixHex(accent, '#0e1512', 0.72);
      heroMid = amoled ? '#000000' : mixHex(accent, '#0e1512', 0.86);
      heroEnd = amoled ? '#000000' : '#121b16';
      heroGlow = amoled ? rgbaOf(accent, 0.10) : rgbaOf(accent, 0.15);
      heroBorder = rgbaOf(accent, amoled ? 0.28 : 0.14);
      accentGlow = rgbaOf(accent, amoled ? 0.06 : 0.16);
      primaryGlow = rgbaOf(accent, 0.55);
      chartEnd = mixHex(accent, '#000000', 0.35);
      divider = 'rgba(255,255,255,.09)';
    } else {
      primary = darkenForContrast(accent, '#ffffff', 4.5);
      onPrimary = '#FFFFFF';
      primaryContainer = mixHex(accent, '#ffffff', 0.78);
      onPrimaryContainer = darkenForContrast(accent, '#ffffff', 4.5);
      secondaryContainer = mixHex(accent, '#ffffff', 0.86);
      onSecondaryContainer = darkenForContrast(accent, '#ffffff', 4.5);
      heroStart = mixHex(accent, '#ffffff', 0.78);
      heroMid = mixHex(accent, '#ffffff', 0.90);
      heroEnd = '#ffffff';
      heroGlow = rgbaOf(accent, 0.18);
      heroBorder = rgbaOf(primary, 0.18);
      accentGlow = rgbaOf(accent, 0.16);
      primaryGlow = rgbaOf(primary, 0.25);
      chartEnd = mixHex(primary, '#000000', 0.18);
      divider = 'rgba(0,0,0,.08)';
    }

    if (amoled) {
      bg = '#000000';
      bg2 = '#000000';
      surface = '#000000';
      surfaceContainer = '#000000';
      surfaceContainerHigh = '#0b0b0b';
      surfaceContainerHighest = '#161616';
      outline = '#68726a';
      outlineVariant = '#262626';
      heroEnd = '#000000';
    } else if (dark) {
      bg = mixHex('#0e1512', accent, 0.14);
      bg2 = mixHex('#0c1310', accent, 0.10);
      surface = mixHex('#101713', accent, 0.16);
      surfaceContainer = mixHex('#151e19', accent, 0.18);
      surfaceContainerHigh = mixHex('#1b2721', accent, 0.22);
      surfaceContainerHighest = mixHex('#22312a', accent, 0.26);
      outline = mixHex('#85958a', accent, 0.20);
      outlineVariant = mixHex('#3c4b42', accent, 0.22);
      heroEnd = bg2;
    } else {
      bg = mixHex('#f5faf6', accent, 0.13);
      bg2 = mixHex('#eef5ef', accent, 0.18);
      surface = mixHex('#ffffff', accent, 0.04);
      surfaceContainer = mixHex('#ffffff', accent, 0.07);
      surfaceContainerHigh = mixHex('#eaf2ec', accent, 0.22);
      surfaceContainerHighest = mixHex('#dfe9e1', accent, 0.28);
      outline = mixHex('#7a857d', accent, 0.15);
      outlineVariant = mixHex('#d5ddd6', accent, 0.25);
      heroEnd = surface;
    }

    root.style.setProperty('--primary', primary);
    root.style.setProperty('--on-primary', onPrimary);
    root.style.setProperty('--primary-container', primaryContainer);
    root.style.setProperty('--on-primary-container', onPrimaryContainer);
    root.style.setProperty('--secondary-container', secondaryContainer);
    root.style.setProperty('--on-secondary-container', onSecondaryContainer);
    root.style.setProperty('--accent-glow', accentGlow);
    root.style.setProperty('--primary-glow', primaryGlow);
    root.style.setProperty('--bg', bg);
    root.style.setProperty('--bg2', bg2);
    root.style.setProperty('--surface', surface);
    root.style.setProperty('--surface-container', surfaceContainer);
    root.style.setProperty('--surface-container-high', surfaceContainerHigh);
    root.style.setProperty('--surface-container-highest', surfaceContainerHighest);
    root.style.setProperty('--outline', outline);
    root.style.setProperty('--outline-variant', outlineVariant);
    root.style.setProperty('--hero-start', heroStart);
    root.style.setProperty('--hero-mid', heroMid);
    root.style.setProperty('--hero-end', heroEnd);
    root.style.setProperty('--hero-glow', heroGlow);
    root.style.setProperty('--hero-border', heroBorder);
    root.style.setProperty('--chart-end', chartEnd);
    root.style.setProperty('--divider', divider);
    root.style.setProperty('--heat-1', rgbaOf(accent, 0.18));
    root.style.setProperty('--heat-2', rgbaOf(accent, 0.36));
    root.style.setProperty('--heat-3', rgbaOf(accent, 0.58));
    root.style.setProperty('--heat-4', accent);

    try {
      var vars = {};
      ['--primary','--on-primary','--primary-container','--on-primary-container',
       '--secondary-container','--on-secondary-container','--accent-glow','--primary-glow',
       '--bg','--bg2','--surface','--surface-container','--surface-container-high',
       '--surface-container-highest','--outline','--outline-variant','--hero-start',
       '--hero-mid','--hero-end','--hero-glow','--hero-border','--chart-end','--divider',
       '--heat-1','--heat-2','--heat-3','--heat-4'].forEach(function (name) {
        vars[name] = root.style.getPropertyValue(name);
      });
      localStorage.setItem('dsh-theme-cache', JSON.stringify({
        theme: root.dataset.theme, amoled: root.dataset.amoled, bg: bg, vars: vars
      }));
    } catch (e) {}

    var nav = surfaceContainer;
    var key = bg + '|' + nav + '|' + (dark ? '0' : '1');
    if (key !== lastBarsKey && bridge && typeof bridge.setSystemBars === 'function') {
      lastBarsKey = key;
      try { bridge.setSystemBars(bg, nav, !dark); } catch (e) {}
    }
  }

  /* ---------- rendering ---------- */
  function renderChart(id, days) {
    var el = $(id);
    days = Array.isArray(days) ? days : [];
    var max = 1;
    days.forEach(function (d) { max = Math.max(max, Number(d.count) || 0); });
    var html = '';
    days.forEach(function (d) {
      var count = Number(d.count) || 0;
      var pct = count > 0 ? Math.max(5, Math.round(count / max * 100)) : 0;
      html += '<div class="chart-col">' +
        '<div class="chart-value">' + (count > 0 ? esc(fmt(count)) : '') + '</div>' +
        '<div class="chart-track"><div class="chart-bar' + (count > 0 ? '' : ' empty') + '" style="height:' + (count > 0 ? pct : 0) + '%"></div></div>' +
        '<div class="chart-label">' + esc(d.label || '') + '</div>' +
        '</div>';
    });
    el.innerHTML = html;
  }

  function renderSparkline(days, range) {
    var el = $('statsSpark');
    days = Array.isArray(days) ? days : [];
    var n = days.length;
    var max = 1;
    days.forEach(function (d) { max = Math.max(max, Number(d.count) || 0); });
    var points = [];
    for (var i = 0; i < n; i++) {
      var x = n <= 1 ? 300 : (i * 600 / (n - 1));
      var y = 68 - (Number(days[i].count) || 0) / max * 58;
      points.push({ x: x, y: y });
    }
    if (!points.length) { el.innerHTML = ''; return; }
    var line = points.map(function (p, idx) { return (idx === 0 ? 'M' : 'L') + p.x.toFixed(1) + ',' + p.y.toFixed(1); }).join(' ');
    var area = line + ' L600,76 L0,76 Z';
    var last = points[points.length - 1];
    el.innerHTML = '<path class="spark-area" d="' + area + '"></path>' +
      '<path class="spark-line" d="' + line + '"></path>' +
      '<circle class="spark-dot" cx="' + last.x.toFixed(1) + '" cy="' + last.y.toFixed(1) + '" r="3.2"></circle>';
    var axis = $('statsAxis');
    var labels = AXIS_LABELS[range] || AXIS_LABELS.week;
    axis.innerHTML = '<span>' + esc(labels[0]) + '</span><span>' + esc(labels[1]) + '</span><span>' + esc(labels[2]) + '</span>';
  }

  function renderHeat(days30) {
    var el = $('statsHeat');
    days30 = Array.isArray(days30) ? days30 : [];
    var max = 1, sum = 0;
    days30.forEach(function (d) {
      var c = Number(d.count) || 0;
      sum += c;
      max = Math.max(max, c);
    });
    var html = '';
    days30.forEach(function (d, idx) {
      var count = Number(d.count) || 0;
      var level = count <= 0 ? 0 : Math.min(4, Math.max(1, Math.ceil(count / max * 4)));
      var label = String(d.label || '').split('-').pop() || '';
      html += '<div class="heat-cell' + (level > 0 ? ' lv' + level : '') + (idx === days30.length - 1 ? ' today' : '') + '" title="' + esc((d.date || '') + '：' + count + ' 次') + '">' +
        '<span>' + esc(label) + '</span></div>';
    });
    el.innerHTML = html;
    $('statsHeatNote').textContent = '30 天共 ' + fmt(sum) + ' 次';
  }

  function renderRank(stats) {
    var el = $('statsRank');
    var list = rankMode === 'month' ? (stats.topMonth || []) : (stats.topToday || []);
    document.querySelectorAll('#rankMode button').forEach(function (b) {
      b.classList.toggle('active', b.getAttribute('data-rank-mode') === rankMode);
    });
    if (!list.length) {
      el.innerHTML = '<div class="empty">暂无数据</div>';
      return;
    }
    var html = '';
    list.forEach(function (t, i) {
      html += '<div class="rank-row' + (i === 0 ? ' top1' : '') + '">' +
        '<span class="rank-index">' + (i + 1) + '</span>' +
        '<span class="rank-name">' + esc(t.domain) + '</span>' +
        '<span class="rank-count">' + esc(fmt(t.count)) + '</span>' +
        '</div>';
    });
    el.innerHTML = html;
  }

  function renderByRule(byRule) {
    var el = $('statsByRule');
    byRule = Array.isArray(byRule) ? byRule : [];
    var html = '<div class="rule-row header"><span class="rname">规则</span><span class="rc">今日</span><span class="rc">本月</span><span class="rc">累计</span></div>';
    if (!byRule.length) {
      el.innerHTML = html + '<div class="empty">暂无数据</div>';
      return;
    }
    byRule.forEach(function (r) {
      html += '<div class="rule-row">' +
        '<span class="rname">' + esc(r.name || '') + '</span>' +
        '<span class="rc">' + esc(fmt(r.today)) + '</span>' +
        '<span class="rc">' + esc(fmt(r.month)) + '</span>' +
        '<span class="rc">' + esc(fmt(r.total)) + '</span>' +
        '</div>';
    });
    el.innerHTML = html;
  }

  function renderRecentInto(id, recent, limit) {
    var el = $(id);
    recent = Array.isArray(recent) ? recent : [];
    recent = recent.slice(0, limit || 12);
    if (!recent.length) {
      el.innerHTML = '<div class="empty">暂无数据</div>';
      return;
    }
    var html = '';
    recent.forEach(function (r) {
      html += '<div class="recent-row">' +
        '<span class="recent-time">' + esc(r.time || '') + '</span>' +
        '<span class="recent-domain">' + esc(r.domain || '') + '</span>' +
        '<span class="recent-rule">' + esc(r.rule || '') + '</span>' +
        '</div>';
    });
    el.innerHTML = html;
  }

  function kindLabel(kind) {
    return kind === 'block' ? '拦截' : (kind === 'rule' ? '规则' : '运行');
  }

  function logEntryHtml(e) {
    var resultClass = '';
    if (e.result && e.result.indexOf('失败') >= 0) resultClass = ' fail';
    else if (e.kind !== 'block' && e.result && (e.result.indexOf('成功') >= 0 || e.result.indexOf('已更新') >= 0 || e.result.indexOf('已是最新') >= 0)) resultClass = ' ok';
    return '<div class="log-entry">' +
      '<div class="log-top"><span class="log-time">' + esc(e.time || '') + '</span>' +
      '<span class="log-badge ' + esc(e.kind) + '">' + kindLabel(e.kind) + '</span>' +
      (e.result ? '<span class="log-result' + resultClass + '">' + esc(e.result) + '</span>' : '') +
      '</div>' +
      '<div class="log-title">' + esc(e.title || '') + '</div>' +
      (e.detail ? '<div class="log-detail">' + esc(e.detail) + '</div>' : '') +
      (e.url ? '<div class="log-url">' + esc(e.url) + '</div>' : '') +
      '</div>';
  }

  function renderLogEntries(container, entries) {
    if (!entries || !entries.length) {
      container.innerHTML = '<div class="empty">暂无数据</div>';
      return;
    }
    var html = '';
    entries.forEach(function (e) { html += logEntryHtml(e); });
    container.innerHTML = html;
  }

  function renderRules(rules) {
    var el = $('ruleCards');
    rules = Array.isArray(rules) ? rules : [];
    var html = '';
    rules.forEach(function (r) {
      var statusText = r.status === 'ok' ? '正常' : (r.status === 'fail' ? '失败' : '—');
      var statusClass = r.status === 'ok' ? ' ok' : (r.status === 'fail' ? ' fail' : '');
      var mark = r.id === 'awa' ? 'A' : (r.id === 'anti' ? 'AD' : '小');
      var markClass = r.id === 'awa' ? '' : (' ' + r.id);
      html += '<div class="source-card">' +
        '<div class="source-head">' +
          '<div class="source-mark' + markClass + '">' + esc(mark) + '</div>' +
          '<div class="source-name"><h3>' + esc(r.name) + '</h3></div>' +
          '<span class="source-status' + statusClass + '">' + statusText + '</span>' +
        '</div>' +
        '<div class="source-grid">' +
          '<div><span>规则版本</span><b>' + esc(r.version || '—') + '</b></div>' +
          '<div><span>规则数量</span><b>' + esc(fmt(r.count)) + '</b></div>' +
        '</div>' +
        '<div class="source-times">' +
          '<span>云端同步时间 <b>' + esc(r.updated || '—') + '</b></span>' +
          '<span>本地同步时间 <b>' + esc(r.fetched || '—') + '</b></span>' +
        '</div>' +
        (r.error ? '<div class="source-error">' + esc(r.error) + '</div>' : '') +
        '<div class="source-action"><button class="btn tonal small" type="button" data-target="' + esc(r.id) + '"' + (state && (state.busy || state.updating) ? ' disabled' : '') + '>更新 ' + esc(r.name) + '</button></div>' +
        '</div>';
    });
    el.innerHTML = html;
  }

  function renderSettings() {
    if (!state || !state.theme) return;
    var t = state.theme;
    var dark = effectiveDark(t);

    document.querySelectorAll('#themeMode button').forEach(function (b) {
      b.classList.toggle('active', b.getAttribute('data-theme-mode') === (t.mode || 'auto'));
    });
    var amoledRow = $('amoledRow');
    amoledRow.hidden = !dark;
    var sw = $('amoledSwitch');
    sw.classList.toggle('on', !!t.amoled);
    sw.setAttribute('aria-checked', t.amoled ? 'true' : 'false');

    var systemAvailable = !!(t.systemAccent && /^#[0-9a-fA-F]{6}$/.test(t.systemAccent));
    var html = '';
    html += '<button class="accent-option' + (t.accent === 'system' ? ' selected' : '') + '" type="button" data-accent="system"' + (systemAvailable ? '' : ' disabled') + '>' +
      '<span class="accent-dot system"></span><span>系统取色</span></button>';
    ACCENTS.forEach(function (a) {
      html += '<button class="accent-option' + (t.accent === a.id ? ' selected' : '') + '" type="button" data-accent="' + a.id + '">' +
        '<span class="accent-dot" style="background:' + a.hex + '"></span><span>' + esc(a.name) + '</span></button>';
    });
    $('accentGrid').innerHTML = html;

    var hideSwitch = $('hideRecentsSwitch');
    hideSwitch.classList.toggle('on', !!state.hideRecents);
    hideSwitch.setAttribute('aria-checked', state.hideRecents ? 'true' : 'false');
    var keepSwitch = $('keepAliveSwitch');
    keepSwitch.classList.toggle('on', !!state.keepAlive);
    keepSwitch.setAttribute('aria-checked', state.keepAlive ? 'true' : 'false');
    var keepTodayRow = $('keepAliveTodayRow');
    var keepTodaySwitch = $('keepAliveTodaySwitch');
    keepTodayRow.classList.toggle('disabled', !state.keepAlive);
    keepTodaySwitch.disabled = !state.keepAlive;
    keepTodaySwitch.classList.toggle('on', !!state.keepAliveShowToday);
    keepTodaySwitch.setAttribute('aria-checked', state.keepAliveShowToday ? 'true' : 'false');
    var batterySwitch = $('batterySwitch');
    batterySwitch.classList.toggle('on', !!state.batteryUnrestricted);
    batterySwitch.setAttribute('aria-checked', state.batteryUnrestricted ? 'true' : 'false');

    var modeLabels = { root: 'Root 模式', vpn: '隧道模式' };
    $('modeLabel').textContent = state.mode ? modeLabels[state.mode] : '未选择';
    $('modeDesc').textContent = state.mode === 'vpn'
      ? '系统 VPN 通道，无需 Root'
      : (state.mode === 'root' ? 'KernelSU + mihomo TUN' : '请选择拦截方式');
    $('modeButton').textContent = state.mode ? '切换' : '选择';
    $('modeButton').disabled = !state.mode ? false : (!!state.running || !!state.busy);
  }

  function renderModeModal() {
    if (!state) return;
    var modal = $('modeModal');
    if (!state.mode) modeModalOpen = true;
    modal.hidden = !modeModalOpen;
    if (modal.hidden) return;
    var rootBtn = $('modeRootButton');
    var canRoot = !!state.rootChecked && !!state.rootAvailable && !rootRecheckPending;
    rootBtn.disabled = !canRoot;
    $('modeVpnButton').classList.toggle('active', state.mode === 'vpn');
    rootBtn.classList.toggle('active', state.mode === 'root');
    $('modeClose').hidden = !state.mode;
    var hint = $('modeRootHint');
    if (rootRecheckPending || !state.rootChecked) {
      hint.textContent = '正在检测 Root 权限…';
      hint.classList.remove('ok');
    } else if (state.rootAvailable) {
      hint.textContent = 'Root 权限已就绪';
      hint.classList.add('ok');
    } else {
      hint.textContent = '未检测到 Root 权限，请在 KernelSU 中授权后重新检测';
      hint.classList.remove('ok');
    }
  }

  function chooseMode(mode) {
    if (!state) return;
    if (mode === 'root' && (!state.rootChecked || !state.rootAvailable || rootRecheckPending)) return;
    if (state.mode && (state.running || state.busy)) {
      showError('请先关闭拦截，再切换运行模式');
      return;
    }
    var result = '';
    try { result = bridge.setMode(mode); } catch (e) { result = 'error'; }
    if (result === 'ok') {
      modeModalOpen = false;
      showError('');
      poll();
    } else if (result === 'no_root') {
      showError('未检测到 Root 权限，请在 KernelSU 中授权后重新检测');
    } else if (result === 'running') {
      showError('请先关闭拦截，再切换运行模式');
    } else if (result === 'legacy') {
      showError('检测到旧版核心仍在运行，请重启手机后再试');
    } else {
      showError('切换运行模式失败');
    }
  }

  function recheckRoot() {
    if (rootRecheckPending) return;
    rootRecheckPending = true;
    renderModeModal();
    try { bridge.refreshRootCheck(); } catch (e) {}
    setTimeout(function () {
      rootRecheckPending = false;
      poll();
    }, 1300);
  }

  function sumRuleCount() {
    // Engine reports the deduplicated union (+ IP-CIDR); the three
    // sources overlap heavily, so summing per-source counts overstates.
    if (Number(state.totalRuleCount) > 0) return Number(state.totalRuleCount);
    var total = 0;
    (state.rules || []).forEach(function (r) { total += Number(r.count) || 0; });
    return total;
  }

  function renderStats(stats) {
    $('statsBigToday').textContent = fmt(stats.today);
    $('statsMonth').textContent = fmt(stats.month);
    $('statsTotal').textContent = fmt(stats.total);
    $('statsWeekSum').textContent = '合计 ' + fmt(stats.week) + ' 次';
    renderChart('statsChart', stats.days || []);
    renderHeat(stats.days30 || []);
    renderRank(stats);
    renderRecentInto('recentList', stats.recent || [], 12);
    renderByRule(stats.byRule || []);
    $('statsRuleCount').textContent = fmt(sumRuleCount());
    $('statsLastCollected').textContent = state.lastCollected || '—';
    $('statsLastReset').textContent = state.lastReset || '—';
  }

  function rangeDays(range) {
    return range === 'year' ? 365 : (range === 'month' ? 30 : 7);
  }

  function renderHistory() {
    var h = historyCache[rangeMode];
    if (!h) return;
    var days = Number(h.days) || rangeDays(rangeMode);
    renderSparkline(h.points || [], rangeMode);
    $('statsWeekChip').textContent = '近 ' + days + ' 天 ' + fmt(h.total) + ' 次';
    $('statsDelta').textContent = '日均 ' + fmt(h.avg) + ' 次';
    $('statsAvg').textContent = fmt(h.avg);
    $('statsAvgLabel').textContent = '日均（' + days + ' 天）';
    document.querySelectorAll('#chartRange button').forEach(function (b) {
      b.classList.toggle('active', b.getAttribute('data-range') === rangeMode);
    });
  }

  function loadHistory(range) {
    if (!bridge || typeof bridge.getHistory !== 'function') return;
    try {
      var raw = bridge.getHistory(range);
      var h = JSON.parse(raw);
      if (!h || !h.points) return;
      historyCache[range] = h;
      if (range === rangeMode) renderHistory();
    } catch (e) {}
  }

  function applyTab() {
    ['home', 'stats', 'rules', 'logs', 'settings'].forEach(function (t) {
      $('tab-' + t).hidden = t !== activeTab;
    });
    document.querySelectorAll('.nav-item').forEach(function (b) {
      b.classList.toggle('active', b.getAttribute('data-tab') === activeTab);
    });
    $('main').scrollTop = 0;
    if (activeTab === 'logs') loadLogs();
  }

  function loadLogs() {
    if (logPollBusy || !bridge || typeof bridge.getLogs !== 'function') return;
    logPollBusy = true;
    try {
      var raw = bridge.getLogs(logFilter, 300);
      renderLogEntries($('logList'), JSON.parse(raw));
    } catch (e) {
      $('logList').innerHTML = '<div class="empty">日志读取失败</div>';
    } finally {
      logPollBusy = false;
    }
  }

  function render() {
    if (!state) return;
    var stats = state.stats || {};
    showError(state.error || '');
    applyTheme();

    $('appVersion').textContent = state.version ? 'v' + state.version : '';
    var chip = $('statusChip');
    var chipText = $('statusChipText');
    if (state.busy) {
      chip.className = 'status-chip busy';
      chipText.textContent = state.busyText || '处理中';
    } else if (state.updating) {
      chip.className = 'status-chip busy';
      chipText.textContent = '正在更新规则';
    } else if (state.running) {
      chip.className = 'status-chip on';
      chipText.textContent = state.mode === 'vpn' ? '隧道运行中' : '运行中';
    } else {
      chip.className = 'status-chip';
      chipText.textContent = '已关闭';
    }

    var sw = $('mainSwitch');
    sw.classList.toggle('on', !!state.running);
    sw.setAttribute('aria-checked', state.running ? 'true' : 'false');
    sw.disabled = !!state.busy || !state.mode;
    $('heroState').textContent = state.busy ? (state.busyText || '处理中') : (state.updating ? '正在更新规则（可开关）' : (state.running ? '运行中' : '已关闭'));

    $('homeToday').textContent = fmt(stats.today);
    $('homeWeek').textContent = fmt(stats.week);
    $('homeTotal').textContent = fmt(stats.total);
    renderChart('homeChart', stats.days || []);
    renderRecentInto('homeRecent', stats.recent || [], 5);

    renderStats(stats);
    if (stats.total !== lastHistoryTotal) {
      lastHistoryTotal = stats.total;
      historyCache = {};
    }
    if (!historyCache[rangeMode]) loadHistory(rangeMode);
    renderRules(state.rules || []);
    $('totalRuleCount').textContent = fmt(sumRuleCount());
    renderLogEntries($('ruleLogList'), state.ruleLogs || []);
    renderSettings();
    if (aboutOpen) renderAbout();
    renderModeModal();
    var autoSwitch = $('autoUpdateSwitch');
    if (autoSwitch) {
      autoSwitch.classList.toggle('on', !!state.autoUpdate);
      autoSwitch.setAttribute('aria-checked', state.autoUpdate ? 'true' : 'false');
    }
    $('updateAll').disabled = !!state.busy || !!state.updating;
    $('clearStats').disabled = !!state.busy;
    $('clearRuleLogs').disabled = !!state.busy;
  }

  function poll() {
    if (pollBusy) return;
    pollBusy = true;
    try {
      if (!bridge || typeof bridge.getState !== 'function') throw new Error('bridge unavailable');
      state = JSON.parse(bridge.getState());
      render();
    } catch (e) {
      showError('状态读取失败');
      $('statusChip').className = 'status-chip';
      $('statusChipText').textContent = '异常';
    } finally {
      pollBusy = false;
    }
  }

  function toggleSwitch() {
    if (!state || state.busy || Date.now() < lockUntil) return;
    lockUntil = Date.now() + 2200;
    try { bridge.setEnabled(!state.running); } catch (e) { showError('操作失败'); }
  }

  function updateRules(target) {
    if (!state || state.updating || Date.now() < lockUntil) return;
    lockUntil = Date.now() + 2200;
    try { bridge.updateRules(target); } catch (e) { showError('更新失败'); }
  }

  function clearStats() {
    if (!state || state.busy || Date.now() < lockUntil) return;
    var button = $('clearStats');
    if (!clearStatsArmed) {
      clearStatsArmed = true;
      button.textContent = '再点一次';
      clearStatsTimer = setTimeout(function () {
        clearStatsArmed = false;
        button.textContent = '清空统计';
      }, 5000);
      return;
    }
    clearStatsArmed = false;
    clearTimeout(clearStatsTimer);
    button.textContent = '清空统计';
    lockUntil = Date.now() + 1200;
    try { bridge.clearStats(); } catch (e) { showError('清空失败'); }
    setTimeout(function () { poll(); }, 350);
  }

  function clearAllLogs() {
    var button = $('clearLogs');
    if (!clearLogsArmed) {
      clearLogsArmed = true;
      button.style.width = button.getBoundingClientRect().width + 'px';
      button.textContent = '确认删除';
      button.classList.add('armed');
      clearLogsTimer = setTimeout(function () {
        clearLogsArmed = false;
        button.textContent = '清空全部日志';
        button.style.width = '';
        button.classList.remove('armed');
      }, 5000);
      return;
    }
    clearLogsArmed = false;
    clearTimeout(clearLogsTimer);
    button.textContent = '清空全部日志';
    button.style.width = '';
    button.classList.remove('armed');
    try { bridge.clearLogs('all'); } catch (e) { showError('清空日志失败'); }
    setTimeout(function () { poll(); if (activeTab === 'logs') loadLogs(); }, 400);
  }

  function clearRuleLogs() {
    var button = $('clearRuleLogs');
    if (!clearRuleLogsArmed) {
      clearRuleLogsArmed = true;
      button.style.width = button.getBoundingClientRect().width + 'px';
      button.textContent = '确认删除';
      button.classList.add('armed');
      clearRuleLogsTimer = setTimeout(function () {
        clearRuleLogsArmed = false;
        button.textContent = '清空日志';
        button.style.width = '';
        button.classList.remove('armed');
      }, 5000);
      return;
    }
    clearRuleLogsArmed = false;
    clearTimeout(clearRuleLogsTimer);
    button.textContent = '清空日志';
    button.style.width = '';
    button.classList.remove('armed');
    try { bridge.clearLogs('rule'); } catch (e) { showError('清空日志失败'); }
    setTimeout(function () { poll(); if (activeTab === 'logs') loadLogs(); }, 400);
  }

  function syncThemeLocal() {
    applyTheme();
    renderSettings();
  }

  function setThemeMode(mode) {
    if (!state || !state.theme) return;
    state.theme.mode = mode;
    syncThemeLocal();
    try { bridge.setThemeMode(mode); } catch (e) {}
    poll();
  }

  function toggleAmoled() {
    if (!state || !state.theme) return;
    state.theme.amoled = !state.theme.amoled;
    syncThemeLocal();
    try { bridge.setAmoled(!!state.theme.amoled); } catch (e) {}
    poll();
  }

  function setAccent(accent) {
    if (!state || !state.theme) return;
    state.theme.accent = accent;
    syncThemeLocal();
    try { bridge.setAccent(accent); } catch (e) {}
    poll();
  }

  function renderAbout() {
    if (!state) return;
    $('aboutVersion').textContent = '版本 ' + (state.version || '—');
    var status = $('aboutUpdateStatus');
    status.className = 'about-update';
    if (appUpdate.checking) {
      status.textContent = '正在检查更新…';
    } else if (appUpdate.error) {
      status.textContent = appUpdate.error;
      status.classList.add('error');
    } else if (appUpdate.available && appUpdate.latest) {
      status.textContent = '有可用更新：v' + appUpdate.latest + '，点击下载';
      status.classList.add('available');
    } else if (appUpdate.checked) {
      status.textContent = '已是最新版本';
    } else {
      status.textContent = '正在检查更新…';
    }
    var desc = $('aboutUpdatesDesc');
    if (desc) {
      desc.textContent = appUpdate.checking ? '正在检查 GitHub 最新版本…'
        : appUpdate.error ? '检查失败，点击重试'
        : appUpdate.available ? '发现 v' + appUpdate.latest + '，点击下载 APK'
        : appUpdate.checked ? '已是最新版本，点击重新检查'
        : '检查 GitHub 最新版本';
    }
    var sw = $('storeLogsSwitch');
    if (sw) {
      sw.classList.toggle('on', !!state.storeLogs);
      sw.setAttribute('aria-checked', state.storeLogs ? 'true' : 'false');
    }
  }

  function checkAppUpdate() {
    if (!state || appUpdate.checking) return;
    appUpdate.checking = true;
    appUpdate.checked = false;
    appUpdate.error = '';
    appUpdate.available = false;
    renderAbout();
    try {
      if (!bridge || typeof bridge.checkAppUpdate !== 'function') throw new Error('unavailable');
      bridge.checkAppUpdate();
    } catch (e) {
      appUpdate.checking = false;
      appUpdate.checked = true;
      appUpdate.error = '检查更新不可用';
      renderAbout();
    }
  }

  function openAbout() {
    aboutOpen = true;
    $('aboutPage').hidden = false;
    $('aboutPage').scrollTop = 0;
    renderAbout();
    checkAppUpdate();
  }

  function closeAbout() {
    aboutOpen = false;
    $('aboutPage').hidden = true;
  }

  function toggleStoreLogs() {
    if (!state) return;
    state.storeLogs = !state.storeLogs;
    renderAbout();
    try { bridge.setStoreLogs(!!state.storeLogs); } catch (e) {}
    poll();
  }

  window.dshUpdateResult = function (raw) {
    var info;
    try {
      info = typeof raw === 'string' ? JSON.parse(raw) : raw;
    } catch (e) {
      info = null;
    }
    var isAuto = !!(info && info.auto);
    appUpdate.checking = false;
    if (info && info.available) {
      appUpdate.available = true;
      appUpdate.current = info.current ? String(info.current) : appUpdate.current;
      appUpdate.latest = info.latest ? String(info.latest) : '';
      appUpdate.releaseUrl = info.releaseUrl ? String(info.releaseUrl) : '';
      appUpdate.apkUrl = info.apkUrl ? String(info.apkUrl) : '';
      appUpdate.notes = info.notes ? String(info.notes) : '';
      appUpdate.error = '';
      appUpdate.checked = true;
    } else if (!isAuto) {
      // Manual check reports its outcome in About; the daily auto
      // check stays completely silent unless an update exists.
      appUpdate.checked = true;
      appUpdate.error = info && info.error ? String(info.error) : '';
      appUpdate.available = false;
      appUpdate.current = info && info.current ? String(info.current) : '';
      appUpdate.latest = info && info.latest ? String(info.latest) : '';
      appUpdate.releaseUrl = info && info.releaseUrl ? String(info.releaseUrl) : '';
      appUpdate.apkUrl = info && info.apkUrl ? String(info.apkUrl) : '';
      appUpdate.notes = info && info.notes ? String(info.notes) : '';
    }
    renderAbout();
    if (isAuto && appUpdate.available) showUpdateModal();
  };

  function showUpdateModal() {
    try {
      var today = new Date().toDateString();
      if (localStorage.getItem('updateDismissed') === appUpdate.latest + '|' + today) return;
    } catch (e) {}
    $('updateModalTitle').textContent = '发现新版本 v' + appUpdate.latest;
    $('updateModalNotes').textContent = appUpdate.notes ||
      ('当前版本 v' + (appUpdate.current || (state && state.version) || '') + '，建议更新到最新版本。');
    updateModalOpen = true;
    $('updateModal').hidden = false;
  }

  function dismissUpdateModal() {
    updateModalOpen = false;
    $('updateModal').hidden = true;
    try {
      localStorage.setItem('updateDismissed',
        appUpdate.latest + '|' + new Date().toDateString());
    } catch (e) {}
  }

  // Called by native code on every cold start and on the first
  // manual app open of the day. Silent unless an update exists;
  // a version dismissed with 稍后 is not re-shown that day.
  window.dshDailyUpdateCheck = function () {
    if (appUpdate.checking) return;
    try {
      if (bridge && typeof bridge.checkAppUpdateAuto === 'function') {
        appUpdate.checking = true;
        bridge.checkAppUpdateAuto();
      }
    } catch (e) { appUpdate.checking = false; }
  };

  window.dshHandleBack = function () {
    if (updateModalOpen) {
      dismissUpdateModal();
      return true;
    }
    if (aboutOpen) {
      closeAbout();
      return true;
    }
    return false;
  };

  function toggleAutoUpdate() {
    if (!state) return;
    state.autoUpdate = !state.autoUpdate;
    var sw = $('autoUpdateSwitch');
    sw.classList.toggle('on', !!state.autoUpdate);
    sw.setAttribute('aria-checked', state.autoUpdate ? 'true' : 'false');
    try { bridge.setAutoUpdate(!!state.autoUpdate); } catch (e) {}
    poll();
  }

  function toggleHideRecents() {
    if (!state) return;
    state.hideRecents = !state.hideRecents;
    var sw = $('hideRecentsSwitch');
    sw.classList.toggle('on', !!state.hideRecents);
    sw.setAttribute('aria-checked', state.hideRecents ? 'true' : 'false');
    try { bridge.setHideRecents(!!state.hideRecents); } catch (e) {}
    poll();
  }

  function onUpdateAction() {
    if (appUpdate.checking) return;
    if (appUpdate.available) {
      var url = appUpdate.apkUrl || appUpdate.releaseUrl || DIRECT_APK_URL;
      try { bridge.openUrl(url); } catch (e) {}
      return;
    }
    checkAppUpdate();
  }

  function toggleKeepAliveToday() {
    if (!state || !state.keepAlive) return;
    state.keepAliveShowToday = !state.keepAliveShowToday;
    renderSettings();
    try { bridge.setKeepAliveShowToday(!!state.keepAliveShowToday); } catch (e) {}
    poll();
  }

  function toggleKeepAlive() {
    if (!state) return;
    state.keepAlive = !state.keepAlive;
    var sw = $('keepAliveSwitch');
    sw.classList.toggle('on', !!state.keepAlive);
    sw.setAttribute('aria-checked', state.keepAlive ? 'true' : 'false');
    try { bridge.setKeepAlive(!!state.keepAlive); } catch (e) {}
    renderSettings();
    poll();
  }

  function requestBatteryUnrestricted() {
    try { bridge.requestBatteryUnrestricted(); } catch (e) {}
    setTimeout(poll, 1500);
  }

  function init() {
    document.querySelectorAll('.nav-item').forEach(function (btn) {
      btn.addEventListener('click', function () {
        activeTab = btn.getAttribute('data-tab');
        applyTab();
      });
    });
    $('gotoStats').addEventListener('click', function () {
      activeTab = 'stats';
      applyTab();
    });
    $('mainSwitch').addEventListener('click', toggleSwitch);
    $('updateAll').addEventListener('click', function () { updateRules('all'); });
    $('autoUpdateSwitch').addEventListener('click', toggleAutoUpdate);
    $('clearStats').addEventListener('click', clearStats);
    $('ruleCards').addEventListener('click', function (ev) {
      var target = ev.target.closest ? ev.target.closest('button[data-target]') : null;
      if (target) updateRules(target.getAttribute('data-target'));
    });
    $('clearRuleLogs').addEventListener('click', clearRuleLogs);
    $('clearLogs').addEventListener('click', clearAllLogs);
    $('refreshLogs').addEventListener('click', loadLogs);
    $('logFilters').addEventListener('click', function (ev) {
      var btn = ev.target.closest ? ev.target.closest('button[data-log-filter]') : null;
      if (!btn) return;
      logFilter = btn.getAttribute('data-log-filter');
      document.querySelectorAll('#logFilters .filter-chip').forEach(function (b) {
        b.classList.toggle('active', b === btn);
      });
      loadLogs();
    });
    $('rankMode').addEventListener('click', function (ev) {
      var btn = ev.target.closest ? ev.target.closest('button[data-rank-mode]') : null;
      if (!btn || !state) return;
      rankMode = btn.getAttribute('data-rank-mode');
      renderRank(state.stats || {});
    });
    $('chartRange').addEventListener('click', function (ev) {
      var btn = ev.target.closest ? ev.target.closest('button[data-range]') : null;
      if (!btn) return;
      rangeMode = btn.getAttribute('data-range');
      renderHistory();
      loadHistory(rangeMode);
    });
    $('themeMode').addEventListener('click', function (ev) {
      var btn = ev.target.closest ? ev.target.closest('button[data-theme-mode]') : null;
      if (btn) setThemeMode(btn.getAttribute('data-theme-mode'));
    });
    $('amoledSwitch').addEventListener('click', toggleAmoled);
    $('accentGrid').addEventListener('click', function (ev) {
      var btn = ev.target.closest ? ev.target.closest('button[data-accent]') : null;
      if (btn && !btn.disabled) setAccent(btn.getAttribute('data-accent'));
    });
    $('hideRecentsSwitch').addEventListener('click', toggleHideRecents);
    $('keepAliveSwitch').addEventListener('click', toggleKeepAlive);
    $('keepAliveTodaySwitch').addEventListener('click', toggleKeepAliveToday);
    $('batterySwitch').addEventListener('click', requestBatteryUnrestricted);
    $('modeVpnButton').addEventListener('click', function () { chooseMode('vpn'); });
    $('modeRootButton').addEventListener('click', function () { chooseMode('root'); });
    $('modeRecheck').addEventListener('click', recheckRoot);
    $('modeClose').addEventListener('click', function () {
      if (!state || !state.mode) return;
      modeModalOpen = false;
      renderModeModal();
    });
    $('modeButton').addEventListener('click', function () {
      if (!state || (state.mode && (state.running || state.busy))) return;
      modeModalOpen = true;
      renderModeModal();
    });
    $('openAbout').addEventListener('click', openAbout);
    $('aboutBack').addEventListener('click', closeAbout);
    $('aboutSource').addEventListener('click', function () {
      try { bridge.openUrl(REPO_URL); } catch (e) {}
    });
    $('aboutLicense').addEventListener('click', function () {
      try { bridge.openUrl(NOTICE_URL); } catch (e) {}
    });
    $('aboutUpdates').addEventListener('click', onUpdateAction);
    $('aboutUpdateStatus').addEventListener('click', onUpdateAction);
    $('aboutReleaseNotes').addEventListener('click', function () {
      try { bridge.openUrl(appUpdate.releaseUrl || RELEASES_URL); } catch (e) {}
    });
    $('storeLogsSwitch').addEventListener('click', toggleStoreLogs);
    $('updateLater').addEventListener('click', dismissUpdateModal);
    $('updateNow').addEventListener('click', function () {
      dismissUpdateModal();
      var url = appUpdate.apkUrl || appUpdate.releaseUrl || DIRECT_APK_URL;
      try { bridge.openUrl(url); } catch (e) {}
    });
    $('updateNotesBtn').addEventListener('click', function () {
      dismissUpdateModal();
      try { bridge.openUrl(appUpdate.releaseUrl || RELEASES_URL); } catch (e) {}
    });
    $('exportLogs').addEventListener('click', function () { try { bridge.exportLogs(); } catch (e) {} });
    applyTab();
    poll();
    // Poll gently and only while visible: this UI can stay open in the
    // background and every poll rebuilds the full state on the Java side.
    setInterval(function () { if (!document.hidden) poll(); }, 3000);
    document.addEventListener('visibilitychange', function () {
      if (!document.hidden) poll();
    });
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', init);
  else init();
})();
