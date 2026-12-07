(function () {
  // #389: the views, the search, the side panel for services and servers, and the rules' tooltips
  document.documentElement.classList.add('js');
  var data = JSON.parse(document.getElementById('fleet-data').textContent), help = data.help;
  var byName = {}, byServer = {};
  data.services.forEach(function (s) { byName[s.name] = s; });
  data.servers.forEach(function (s) { byServer[s.id] = s; });
  function each(sel, root, f) { Array.prototype.forEach.call((root || document).querySelectorAll(sel), f); }
  function el(parent, tag, text, cls) {
    var e = document.createElement(tag);
    if (text != null) e.textContent = text;
    if (cls) e.className = cls;
    parent.appendChild(e);
    return e;
  }
  function tone(score) { return score >= 90 ? 'good' : score >= 70 ? 'mid' : 'bad'; }
  function safe(url) { return /^https?:\/\//i.test(url) || url.indexOf(':') < 0; }

  // ------------------------------------------------------------ views
  var views = ['fleet', 'map', 'state', 'packs', 'trace', 'gaps', 'changes'];
  function show(view) {
    if (views.indexOf(view) < 0) view = 'fleet';
    each('.view', null, function (v) { v.classList.toggle('on', v.dataset.view === view); });
    each('.tabs a', null, function (a) {
      a.classList.toggle('on', a.dataset.view === view);
      a.setAttribute('aria-selected', a.dataset.view === view);
    });
    search();
  }
  window.addEventListener('hashchange', function () { show(location.hash.slice(1)); });

  // ------------------------------------------------------------ search
  var input = document.querySelector('.search');
  function search() {
    var q = (input.value || '').trim().toLowerCase();
    var view = document.querySelector('.view.on') || document;
    each('[data-search]', null, function (x) { x.classList.toggle('gone-search', !!q && x.dataset.search.indexOf(q) < 0); });
    each('.nomatch', null, function (x) { x.remove(); });
    // the map: light up the boxes whose service matches
    each('svg.graph', view, function (svg) {
      if (svg.dataset.focus && svg.dataset.focus.indexOf('search:') !== 0) return;
      svg.dataset.focus = q ? 'search:' + q : '';
      svg.classList.toggle('focus', !!q);
      each('.node', svg, function (n) {
        var s = byName[n.dataset.name];
        var text = (n.dataset.name + ' ' + (s && s.note ? [s.note.name, s.note.owner, s.note.description].join(' ') : '') + ' '
          + (n.dataset.servers || '')).toLowerCase();
        n.classList.toggle('on', !!q && text.indexOf(q) >= 0);
      });
      each('.edge', svg, function (e) { e.classList.remove('on'); });
    });
    if (q) {
      each('.grid', view, function (g) {
        if (!g.querySelector('[data-search]:not(.gone-search)')) el(g, 'div', 'Nothing matches "' + q + '".', 'nomatch');
      });
    }
  }
  input.addEventListener('input', search);
  input.addEventListener('keydown', function (e) {
    if (e.key === 'Enter') {
      var view = document.querySelector('.view.on') || document;
      var hits = view.querySelectorAll('.card:not(.gone-search)');
      if (hits.length === 1) hits[0].click();
    }
    if (e.key === 'Escape') { input.value = ''; search(); }
  });
  document.addEventListener('keydown', function (e) {
    if (e.key === '/' && document.activeElement !== input) { e.preventDefault(); input.focus(); }
  });

  // ------------------------------------------------------------ rule tooltips
  var tip = el(document.body, 'div', null, 'tip');
  document.addEventListener('mouseover', function (ev) {
    var r = ev.target.closest('[data-rule]');
    if (!r) { tip.style.display = 'none'; return; }
    var h = help[r.dataset.rule];
    tip.textContent = '';
    el(tip, 'b', (h && h.label) || r.dataset.rule);
    el(tip, 'div', r.dataset.rule + (h && h.severity ? ' · ' + h.severity + ' severity' : ''), 'muted');
    if (h && h.finds) el(tip, 'div', 'Finds: ' + h.finds);
    if (h && h.fix) el(tip, 'div', 'Fix: ' + h.fix);
    tip.style.display = 'block';
    var b = r.getBoundingClientRect(), x = Math.min(b.left, innerWidth - tip.offsetWidth - 12), y = b.bottom + 6;
    if (y + tip.offsetHeight > innerHeight) y = b.top - tip.offsetHeight - 6;
    tip.style.left = Math.max(8, x) + 'px';
    tip.style.top = Math.max(8, y) + 'px';
  });

  // ------------------------------------------------------------ side panel
  var drawer = document.getElementById('drawer'), body = drawer.querySelector('.body'), scrim = document.querySelector('.scrim');
  function open() {
    drawer.classList.add('open');
    drawer.setAttribute('aria-hidden', 'false');
    scrim.hidden = false;
    drawer.scrollTop = 0;
  }
  function close() {
    drawer.classList.remove('open');
    drawer.setAttribute('aria-hidden', 'true');
    scrim.hidden = true;
  }
  drawer.querySelector('.close').addEventListener('click', close);
  scrim.addEventListener('click', close);
  document.addEventListener('keydown', function (e) { if (e.key === 'Escape' && document.activeElement !== input) close(); });

  function note(parent, n) {
    if (!n) return;
    if (n.owner) el(parent, 'div', 'Owner: ' + n.owner, 'muted');
    if (n.description) el(parent, 'p', n.description, 'desc');
    var keys = Object.keys(n.links || {});
    if (keys.length) {
      var l = el(parent, 'div', null, 'links');
      keys.forEach(function (k) {
        var url = n.links[k];
        if (safe(url)) {
          var a = el(l, 'a', k);
          a.href = url;
          a.target = '_blank';
          a.rel = 'noopener';
        } else {
          el(l, 'span', k).title = url;
        }
      });
    }
  }
  function serviceLink(parent, name, prefix) {
    var a = el(parent, 'a', (prefix || '') + ((byName[name] && byName[name].display) || name), 'svc-link');
    a.href = '#';
    a.addEventListener('click', function (e) { e.preventDefault(); if (byName[name]) openService(name); });
    return a;
  }
  function serverLink(parent, id) {
    var s = byServer[id];
    var a = el(parent, 'a', s ? s.display : id, 'svc-link');
    a.href = '#';
    a.addEventListener('click', function (e) { e.preventDefault(); if (s) openServer(id); });
    return a;
  }

  // #395: what is affected if it is down, step by step; "show on the map" lights them up
  function impact(names, list) {
    el(body, 'h4', 'If it is down (' + list.length + ')');
    if (!list.length) { el(body, 'div', 'Nothing in the fleet calls it or consumes what it sends.', 'muted'); return; }
    var steps = {};
    list.forEach(function (a) { (steps[a.step] = steps[a.step] || []).push(a); });
    Object.keys(steps).forEach(function (k) {
      el(body, 'h5', k === '1' ? 'Directly' : k + ' steps away');
      steps[k].forEach(function (a) {
        var it = el(body, 'div', null, 'item');
        serviceLink(it, a.name);
        el(it, 'div', a.via, 'muted');
      });
    });
    var b = el(body, 'button', 'Show on the map', 'chip');
    b.type = 'button';
    b.addEventListener('click', function () {
      location.hash = 'map';
      var hit = {};
      names.concat(list.map(function (a) { return a.name; })).forEach(function (n) { hit[n] = true; });
      each('.env-view:not([hidden]) svg.graph', null, function (svg) {
        svg.dataset.focus = 'impact';
        svg.classList.add('focus');
        each('.node', svg, function (n) { n.classList.toggle('on', !!hit[n.dataset.name]); });
        each('.edge', svg, function (e) { e.classList.toggle('on', !!(hit[e.dataset.from] && hit[e.dataset.to])); });
      });
      close();
    });
  }

  window.openService = function (name, pack) {
    var s = byName[name];
    if (!s) return;
    body.textContent = '';
    el(body, 'h3', s.display);
    if (s.display !== s.name) el(body, 'div', s.name, 'muted');
    if (s.root) el(body, 'div', s.root, 'muted');
    note(body, s.note);
    var stack = Object.keys(s.stack || {});
    if (stack.length) {
      var built = el(body, 'div', null, 'chips stack');
      stack.forEach(function (k) { el(built, 'span', k + (s.stack[k] ? ' ' + s.stack[k] : '')); });
    }

    el(body, 'h4', 'State');
    var head = el(body, 'div');
    el(head, 'b', 'score ' + s.score + ' ', tone(s.score));
    el(head, 'span', '· ' + s.verdict + ' · ' + s.files + ' files · ' + s.entrypoints + ' entrypoints'
      + (s.logCoverage == null ? '' : ' · log coverage ' + s.logCoverage + '%'), 'muted');
    var chips = el(body, 'div', null, 'chips');
    ['high', 'medium', 'low'].forEach(function (k) { el(chips, 'span', (s.severity[k] || 0) + ' ' + k, k); });
    if (s.toFix.length) {
      el(body, 'h4', 'To fix (' + s.toFix.length + ')');
      var ul = el(body, 'ul', null, 'fix');
      s.toFix.forEach(function (f) { el(ul, 'li', f); });
    }

    el(body, 'h4', 'Connections');
    var out = data.links.filter(function (l) { return l.caller === s.name; });
    var inc = data.links.filter(function (l) { return l.callees.indexOf(s.name) >= 0; });
    function link(l, others, arrow) {
      var it = el(body, 'div', null, 'item');
      el(it, 'span', arrow + ' ');
      others.forEach(function (o, i) { if (i) el(it, 'span', ' or '); serviceLink(it, o); });
      el(it, 'span', '  ');
      el(it, 'code', l.target);
      el(it, 'div', l.breaks ? 'trace breaks at ' + l.breaksAt.join(' and ') + ': ' + l.breaks : 'trace goes on', l.breaks ? 'down' : 'up');
    }
    el(body, 'h5', 'Calls (' + out.length + ')');
    if (!out.length) el(body, 'div', 'No call reaches another service.', 'muted');
    out.forEach(function (l) { link(l, l.callees, '→'); });
    el(body, 'h5', 'Called by (' + inc.length + ')');
    if (!inc.length) el(body, 'div', 'No other service calls it.', 'muted');
    inc.forEach(function (l) { link(l, [l.caller], '←'); });
    el(body, 'h5', 'Servers (' + s.servers.length + ')');
    if (!s.servers.length) el(body, 'div', 'No database, Kafka cluster or SFTP server known.', 'muted');
    s.servers.forEach(function (c) {
      var it = el(body, 'div', null, 'item');
      el(it, 'span', c.kind + ' ', 'kind');
      el(it, 'span', ' ');
      serverLink(it, c.id);
      if (c.env) el(it, 'span', '  ' + c.env, 'muted');
      var ul = el(it, 'ul', null, 'lines');
      c.lines.forEach(function (x) { el(ul, 'li', x); });
    });

    if (s.gaps && s.gaps.length) {   // #393
      el(body, 'h4', 'Gaps (' + s.gaps.length + ')');
      s.gaps.forEach(function (g) {
        var it = el(body, 'div', null, 'item');
        el(it, 'b', g.summary);
        var ul = el(it, 'ul', null, 'lines');
        g.evidence.forEach(function (x) { el(ul, 'li', x.replace(/^why: /, '')); });
        el(it, 'pre', 'logast gap . ' + g.id + ' --issue');
      });
    }

    impact([s.name], s.impact || []);

    var packs = Object.keys(s.packScore || {}).sort(function (a, b) { return s.packScore[a] - s.packScore[b]; });
    el(body, 'h4', 'By pack');
    var rules = Object.keys(s.rules).sort(function (a, b) { return s.rules[b] - s.rules[a]; });
    var target = null;
    packs.concat(['other']).forEach(function (p) {
      var mine = rules.filter(function (r) {
        var ps = data.rulePacks[r] || [];
        return p === 'other' ? !ps.some(function (x) { return packs.indexOf(x) >= 0; }) : ps.indexOf(p) >= 0;
      });
      if (p === 'other' && !mine.length) return;
      var sec = el(body, 'div', null, 'pack');
      var h = el(sec, 'h5');
      el(h, 'span', p);
      if (s.packScore[p] != null) el(h, 'span', String(s.packScore[p]), 'pill ' + tone(s.packScore[p]));
      if (!mine.length) el(sec, 'div', 'No findings.', 'muted');
      mine.forEach(function (r) {
        var hp = help[r] || {}, it = el(sec, 'div', null, 'item');
        var line = el(it, 'div');
        el(line, 'b', s.rules[r] + '× ');
        var span = el(line, 'span', null, 'rule');
        span.dataset.rule = r;
        el(span, 'span', hp.label || r);
        el(span, 'span', '  ' + r + (hp.severity ? ' · ' + hp.severity : ''), 'muted');
        if (hp.fix) el(it, 'div', hp.fix, 'muted');
      });
      if (p === pack) target = sec;
    });
    if (s.overrides.length) {
      el(body, 'h4', 'Own settings (' + s.overrides.length + ')');
      s.overrides.forEach(function (o) { el(body, 'div', o, 'item'); });
    }
    if (s.meters.length) {
      el(body, 'h4', 'Meters (' + s.meters.length + ')');
      var m = el(body, 'div', null, 'chips');
      s.meters.forEach(function (x) { el(m, 'span', x); });
    }
    el(body, 'h4', 'Fix it');
    el(body, 'pre', 'cd ' + (s.root || '<' + s.name + '>') + '\nlogast apply .');
    open();
    if (target) {
      target.scrollIntoView({block: 'start'});
      target.classList.add('flash');
    }
  };

  window.openServer = function (id) {
    var s = byServer[id];
    if (!s) return;
    body.textContent = '';
    el(body, 'h3', s.display);
    var sub = el(body, 'div', null, 'muted');
    el(sub, 'span', s.kind, 'kind');
    if (s.note && s.note.external) el(sub, 'span', ' external', 'ext');
    if (s.display !== s.label) el(body, 'div', s.label, 'muted');
    if (s.address) el(body, 'div', s.address, 'muted');
    note(body, s.note);
    el(body, 'h4', 'Used by');
    Object.keys(s.users).forEach(function (env) {
      el(body, 'h5', env || 'every environment');
      s.users[env].forEach(function (name) {
        var it = el(body, 'div', null, 'item');
        serviceLink(it, name);
        var svc = byName[name], ul = el(it, 'ul', null, 'lines');
        (svc ? svc.servers : []).filter(function (c) { return c.id === s.id && c.env === env; })
          .forEach(function (c) { c.lines.forEach(function (x) { el(ul, 'li', x); }); });
      });
    });
    impact([], s.impact || []);
    if (!s.note) {
      el(body, 'h4', 'Name it');
      el(body, 'pre', '# kb/knowledge.yml\nservers:\n  ' + (s.address.replace(/^(address|brokers): /, '').split(',')[0].replace(/:\d+$/, '') || 'host')
        + ':\n    name: …\n    owner: …\n    external: true\n    links: {console: https://…}');
    }
    open();
  };

  // ------------------------------------------------------------ clicks
  document.addEventListener('click', function (e) {
    var chip = e.target.closest('[data-open]');
    if (chip) { e.stopPropagation(); openService(chip.dataset.open); return; }
    if (e.target.closest('a')) return;
    var cell = e.target.closest('td.cell[data-pack]');
    if (cell) { openService(cell.dataset.name, cell.dataset.pack); return; }
    var card = e.target.closest('.card.svc, .card.gap, tr.svc');
    if (card) { openService(card.dataset.name); return; }
    var srv = e.target.closest('.card.srv');
    if (srv) openServer(srv.dataset.server);
  });
  document.addEventListener('keydown', function (e) {
    if (e.key === 'Enter' && e.target.classList && e.target.classList.contains('card')) e.target.click();
  });

  show(location.hash.slice(1));
})();
