/* NOVA VPN — Site logic, phone preview & live release loader */
(function () {
  const LOGO_SVG = `
    <svg class="brand-logo" viewBox="0 0 100 100" aria-hidden="true">
      <defs>
        <linearGradient id="novaLogoGrad" x1="0%" y1="100%" x2="100%" y2="0%">
          <stop offset="0%" stop-color="#E04B00"/>
          <stop offset="50%" stop-color="#FF6A1A"/>
          <stop offset="100%" stop-color="#FFA53A"/>
        </linearGradient>
      </defs>
      <path d="M8 84 L29 16 Q34 6 44 14 L61 55 L77 14 Q82 5 94 15 L70 82 Q65 92 55 84 L39 44 L23 84 Q18 94 8 84 Z" fill="url(#novaLogoGrad)"/>
    </svg>`;

  const DOWNLOAD_URL = (window.NOVA_SITE && window.NOVA_SITE.downloadUrl) ||
    "https://github.com/ahmad-abdullah-chaudary/nova-vpn/releases/latest";

  /* 1. Shared Theme Toggle */
  function initTheme() {
    const saved = localStorage.getItem("nova-theme");
    if (saved === "light" || saved === "dark") {
      document.documentElement.setAttribute("data-theme", saved);
    }
    const btns = document.querySelectorAll("[data-theme-toggle]");
    btns.forEach((btn) => {
      updateThemeIcon(btn);
      btn.addEventListener("click", () => {
        const cur = document.documentElement.getAttribute("data-theme") === "light" ? "light" : "dark";
        const next = cur === "light" ? "dark" : "light";
        document.documentElement.setAttribute("data-theme", next);
        localStorage.setItem("nova-theme", next);
        btns.forEach(updateThemeIcon);
      });
    });
  }

  function updateThemeIcon(btn) {
    const isLight = document.documentElement.getAttribute("data-theme") === "light";
    btn.setAttribute("aria-label", isLight ? "Switch to dark mode" : "Switch to light mode");
    btn.innerHTML = isLight
      ? `<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"/></svg>`
      : `<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2M4.93 4.93l1.41 1.41M17.66 17.66l1.41 1.41M2 12h2M20 12h2M6.34 17.66l-1.41 1.41M19.07 4.93l-1.41 1.41"/></svg>`;
  }

  /* 2. Inject Shared Header & Footer */
  function initChrome() {
    const page = document.body.getAttribute("data-page") || "home";
    const navItems = [
      { id: "features", label: "Features", href: "features.html" },
      { id: "locations", label: "Locations", href: "locations.html" },
      { id: "download", label: "Download", href: "download.html" },
      { id: "changelog", label: "Changelog", href: "changelog.html" },
      { id: "faq", label: "FAQ", href: "faq.html" },
      { id: "about", label: "About", href: "about.html" }
    ];

    const headerMount = document.getElementById("site-header");
    if (headerMount) {
      headerMount.className = "site-header";
      headerMount.innerHTML = `
        <div class="container header-inner">
          <a href="index.html" class="brand" aria-label="NOVA VPN Home">
            ${LOGO_SVG}
            <span>NOVA VPN</span>
          </a>
          <nav class="nav-links" aria-label="Primary">
            ${navItems.map((n) => `<a href="${n.href}" class="nav-link ${page === n.id ? "active" : ""}">${n.label}</a>`).join("")}
          </nav>
          <div class="header-actions">
            <button type="button" class="icon-btn" data-theme-toggle aria-label="Toggle theme"></button>
            <a href="${DOWNLOAD_URL}" target="_blank" rel="noopener noreferrer" class="btn btn-primary btn-sm header-cta-desktop">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" y1="15" x2="12" y2="3"/></svg>
              Download APK
            </a>
            <button type="button" class="icon-btn mobile-menu-btn" id="mobile-menu-toggle" aria-label="Toggle navigation menu" aria-expanded="false">
              <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round"><line x1="4" y1="7" x2="20" y2="7"/><line x1="4" y1="12" x2="20" y2="12"/><line x1="4" y1="17" x2="20" y2="17"/></svg>
            </button>
          </div>
        </div>
        <div class="mobile-nav" id="mobile-nav">
          <a href="index.html" class="nav-link ${page === "home" ? "active" : ""}">Home</a>
          ${navItems.map((n) => `<a href="${n.href}" class="nav-link ${page === n.id ? "active" : ""}">${n.label}</a>`).join("")}
          <a href="support.html" class="nav-link ${page === "support" ? "active" : ""}">Support</a>
          <a href="${DOWNLOAD_URL}" target="_blank" rel="noopener noreferrer" class="btn btn-primary" style="margin-top:8px;">
            Download Latest APK (v2.6.0)
          </a>
        </div>`;
      const menuBtn = document.getElementById("mobile-menu-toggle");
      const mobileNav = document.getElementById("mobile-nav");
      if (menuBtn && mobileNav) {
        menuBtn.addEventListener("click", () => {
          const open = mobileNav.classList.toggle("open");
          menuBtn.setAttribute("aria-expanded", String(open));
        });
      }
    }

    const footerMount = document.getElementById("site-footer");
    if (footerMount) {
      footerMount.className = "site-footer";
      footerMount.innerHTML = `
        <div class="container">
          <div class="footer-grid">
            <div>
              <a href="index.html" class="brand" style="margin-bottom:12px;">
                ${LOGO_SVG}
                <span>NOVA VPN</span>
              </a>
              <p style="margin:8px 0 18px;color:var(--text-secondary);max-width:300px;font-size:0.93rem;">
                Browse Freely. Stay Secure. Lightweight 18 MB Android VPN built on VpnService with 52 countries, real IP verification, and custom proxy support.
              </p>
              <a href="${DOWNLOAD_URL}" target="_blank" rel="noopener noreferrer" class="btn btn-primary btn-sm">
                Download v2.6.0 APK
              </a>
            </div>
            <div class="footer-col">
              <h4>Product</h4>
              <a href="features.html">Features</a>
              <a href="locations.html">52 Locations</a>
              <a href="download.html">Download APK</a>
              <a href="changelog.html">Changelog</a>
            </div>
            <div class="footer-col">
              <h4>Resources</h4>
              <a href="faq.html">FAQ</a>
              <a href="support.html">Support & Troubleshooting</a>
              <a href="about.html">About NOVA VPN</a>
              <a href="${window.NOVA_SITE.repoUrl}" target="_blank" rel="noopener noreferrer">GitHub Releases</a>
            </div>
            <div class="footer-col">
              <h4>Legal</h4>
              <a href="privacy.html">Privacy Policy</a>
              <a href="terms.html">Terms of Service</a>
              <a href="${window.NOVA_SITE.issuesUrl}" target="_blank" rel="noopener noreferrer">Report an Issue</a>
            </div>
          </div>
          <div class="footer-bottom">
            <span>© ${new Date().getFullYear()} NOVA VPN · Built for Android 7.0+ (API 24+)</span>
            <span class="mono" style="font-size:0.8rem;">Version 2.6.0 · 18 MB APK</span>
          </div>
        </div>`;
    }
  }

  /* 3. Scroll Reveal Observer */
  function initReveals() {
    const items = document.querySelectorAll(".reveal");
    if (!items.length || !("IntersectionObserver" in window)) {
      items.forEach((el) => el.classList.add("visible"));
      return;
    }
    const io = new IntersectionObserver(
      (entries) => {
        entries.forEach((entry) => {
          if (entry.isIntersecting) {
            entry.target.classList.add("visible");
            io.unobserve(entry.target);
          }
        });
      },
      { threshold: 0.12 }
    );
    items.forEach((el) => io.observe(el));
  }

  /* 4. Interactive Hero Phone Simulator */
  function initHeroPhone() {
    const root = document.getElementById("hero-phone");
    if (!root) return;

    let status = "disconnected"; // disconnected | connecting | connected
    let country = { code: "SG", name: "Singapore" };
    let timerId = null;
    let tickId = null;
    let seconds = 0;

    function formatTime(sec) {
      const m = String(Math.floor(sec / 60)).padStart(2, "0");
      const s = String(sec % 60).padStart(2, "0");
      return `${m}:${s}`;
    }

    function stopTimers() {
      clearTimeout(timerId);
      clearInterval(tickId);
      timerId = null;
      tickId = null;
    }

    function render() {
      const screen = root.querySelector(".phone-screen");
      const glow = document.getElementById("hero-phone-glow");
      const orb = root.querySelector("#hero-orb");
      const glyph = root.querySelector("#hero-orb-glyph");
      const title = root.querySelector("#hero-status-title");
      const sub = root.querySelector("#hero-status-sub");
      const bodyState = root.querySelector("#hero-state-cards");

      const isConn = status === "connected";
      const isBusy = status === "connecting";

      screen.classList.toggle("is-connected", isConn);
      if (glow) glow.classList.toggle("connected", isConn);
      orb.classList.toggle("connected", isConn);
      orb.classList.toggle("connecting", isBusy);

      if (isConn) {
        glyph.innerHTML = `<svg width="44" height="44" viewBox="0 0 24 24" fill="none" stroke="#22E07A" stroke-width="2.8" stroke-linecap="round" stroke-linejoin="round"><polyline points="20 6 9 17 4 12"/></svg>`;
        title.textContent = "Connected";
        sub.textContent = formatTime(seconds);
        sub.className = "phone-status-sub emerald";
        bodyState.innerHTML = `
          <div style="display:flex;justify-content:center;gap:5px;margin-top:8px;">
            <span class="phone-badge">SOCKS5</span>
            <span class="phone-badge orange">QUIC OK</span>
            <span class="phone-badge blue">DNS SAFE</span>
          </div>
          <div class="phone-card emerald-border" style="display:flex;align-items:center;gap:9px;">
            <span style="font-size:1.3rem;">${window.novaFlag(country.code)}</span>
            <div style="flex:1;min-width:0;">
              <div style="font-weight:700;font-size:0.84rem;">${country.name}</div>
              <div class="mono" style="font-size:0.64rem;color:#22E07A;">Verified via VpnService</div>
            </div>
            <span style="color:#22E07A;font-size:0.8rem;">▾</span>
          </div>
          <div class="phone-card">
            <div class="phone-speed-grid">
              <div>
                <div class="phone-speed-lbl">↓ Download</div>
                <div class="phone-speed-val" id="hero-dl-val">Live</div>
              </div>
              <div class="phone-speed-divider"></div>
              <div>
                <div class="phone-speed-lbl">↑ Upload</div>
                <div class="phone-speed-val" id="hero-ul-val">Active</div>
              </div>
            </div>
          </div>
          <div class="phone-card" style="text-align:center;font-size:0.74rem;font-weight:600;padding:8px;cursor:pointer;" id="hero-disconnect-btn">
            Tap Orb to Disconnect
          </div>`;
        const disc = bodyState.querySelector("#hero-disconnect-btn");
        if (disc) disc.addEventListener("click", toggle);
      } else if (isBusy) {
        glyph.innerHTML = `<svg width="38" height="38" viewBox="0 0 24 24" fill="none" stroke="#FF8638" stroke-width="2.4" stroke-linecap="round"><path d="M18.36 6.64a9 9 0 1 1-12.73 0"/><line x1="12" y1="2" x2="12" y2="12"/></svg>`;
        title.textContent = "Connecting…";
        sub.textContent = `Racing live ${country.name} relays`;
        sub.className = "phone-status-sub";
        bodyState.innerHTML = `
          <div class="phone-card orange-border" style="text-align:center;font-size:0.73rem;color:#FFAD78;">
            Checking TCP handshake & DNS race…
          </div>`;
      } else {
        glyph.innerHTML = `<svg width="42" height="42" viewBox="0 0 24 24" fill="none" stroke="#FFFFFF" stroke-width="2.3" stroke-linecap="round"><path d="M18.36 6.64a9 9 0 1 1-12.73 0"/><line x1="12" y1="2" x2="12" y2="12"/></svg>`;
        title.textContent = "Tap to Connect";
        sub.textContent = "Interactive app preview";
        sub.className = "phone-status-sub";
        bodyState.innerHTML = `
          <div class="phone-card" style="display:flex;align-items:center;gap:8px;font-size:0.76rem;">
            <span style="color:#9AA5BA;">🛡</span>
            <span>Your connection is <strong style="color:#FF6A1A;">unprotected</strong></span>
          </div>
          <div class="phone-card" style="display:flex;align-items:center;gap:9px;">
            <span style="font-size:1.25rem;">${window.novaFlag(country.code)}</span>
            <div style="flex:1;min-width:0;">
              <div style="font-weight:700;font-size:0.82rem;">${country.name}</div>
              <div style="font-size:0.65rem;color:#9AA5BA;">52 countries · Auto fallback</div>
            </div>
            <span style="color:#9AA5BA;">›</span>
          </div>
          <div style="font-size:0.64rem;color:#8D9BB5;margin:10px 2px 2px;letter-spacing:0.06em;text-transform:uppercase;">Quick Switch</div>
          <div class="phone-chips">
            ${["US", "GB", "DE", "CA", "SG", "NL", "JP", "FR"].map((cc) => {
              const found = window.NOVA_SITE.countries.find((x) => x.code === cc);
              return `<button type="button" class="phone-chip ${country.code === cc ? "active" : ""}" data-quick-cc="${cc}">${window.novaFlag(cc)} ${cc}</button>`;
            }).join("")}
          </div>`;
        bodyState.querySelectorAll("[data-quick-cc]").forEach((btn) => {
          btn.addEventListener("click", (e) => {
            e.stopPropagation();
            const cc = btn.getAttribute("data-quick-cc");
            const found = window.NOVA_SITE.countries.find((x) => x.code === cc);
            if (found) {
              country = { code: found.code, name: found.name };
              render();
            }
          });
        });
      }
    }

    function toggle() {
      stopTimers();
      if (status === "disconnected") {
        status = "connecting";
        render();
        timerId = setTimeout(() => {
          status = "connected";
          seconds = 0;
          render();
          tickId = setInterval(() => {
            seconds += 1;
            const sub = root.querySelector("#hero-status-sub");
            if (sub) sub.textContent = formatTime(seconds);
          }, 1000);
        }, 1250);
      } else {
        status = "disconnected";
        seconds = 0;
        render();
      }
    }

    root.querySelector("#hero-orb").addEventListener("click", toggle);
    render();
  }

  /* 5. Interactive Multi-Screen Showcase */
  function initScreenShowcase() {
    const phoneMount = document.getElementById("showcase-phone-body");
    const screenEl = document.getElementById("showcase-phone-screen");
    const tabBtns = document.querySelectorAll("[data-screen-tab]");
    const dockBtns = document.querySelectorAll("[data-showcase-dock]");
    if (!phoneMount || !tabBtns.length) return;

    const screens = {
      home: {
        connected: false,
        dock: "home",
        html: `
          <div class="phone-topbar">
            <span class="phone-circle-btn">?</span>
            <span class="phone-brand">${LOGO_SVG.replace("brand-logo", "").replace("class=\"\"", 'width="20" height="20"')} NOVA VPN</span>
            <span class="phone-circle-btn" style="border-color:rgba(255,106,26,0.5);">↻</span>
          </div>
          <div class="orb-wrap" style="width:150px;height:150px;margin:10px auto;">
            <div class="orb-aura"></div>
            <div class="orb-ring" style="width:124px;height:124px;"></div>
            <div class="orb-core" style="width:104px;height:104px;">
              <svg width="36" height="36" viewBox="0 0 24 24" fill="none" stroke="#FFFFFF" stroke-width="2.3" stroke-linecap="round"><path d="M18.36 6.64a9 9 0 1 1-12.73 0"/><line x1="12" y1="2" x2="12" y2="12"/></svg>
            </div>
          </div>
          <div class="phone-status-title">Tap to Connect</div>
          <div class="phone-status-sub">Top-right button refreshes relays & IP</div>
          <div class="phone-card" style="font-size:0.75rem;">Your connection is <strong style="color:#FF6A1A;">unprotected</strong></div>
          <div class="phone-card">
            <div style="font-size:0.65rem;color:#9AA5BA;">Public IP</div>
            <div class="mono" style="font-size:0.73rem;">Checked live on device</div>
          </div>
          <div class="phone-card orange-border" style="display:flex;align-items:center;gap:8px;">
            <span style="font-size:1.2rem;">🌐</span>
            <div style="flex:1;">
              <div style="font-weight:700;font-size:0.8rem;">Auto Location</div>
              <div style="font-size:0.64rem;color:#9AA5BA;">Fastest verified relay</div>
            </div>
            <span>›</span>
          </div>`
      },
      connected: {
        connected: true,
        dock: "home",
        html: `
          <div class="phone-topbar">
            <span class="phone-circle-btn">?</span>
            <span class="phone-brand">NOVA VPN</span>
            <span class="phone-circle-btn">↻</span>
          </div>
          <div class="orb-wrap connected" style="width:146px;height:146px;margin:8px auto;">
            <div class="orb-aura"></div>
            <div class="orb-ring" style="width:120px;height:120px;"></div>
            <div class="orb-core" style="width:100px;height:100px;">
              <svg width="40" height="40" viewBox="0 0 24 24" fill="none" stroke="#22E07A" stroke-width="2.8" stroke-linecap="round"><polyline points="20 6 9 17 4 12"/></svg>
            </div>
          </div>
          <div class="phone-status-title">Connected</div>
          <div class="phone-status-sub emerald">04:18</div>
          <div style="display:flex;justify-content:center;gap:5px;margin-top:8px;">
            <span class="phone-badge">SOCKS5</span>
            <span class="phone-badge orange">QUIC OK</span>
            <span class="phone-badge blue">DNS SAFE</span>
          </div>
          <div class="phone-card emerald-border" style="display:flex;align-items:center;gap:9px;">
            <span style="font-size:1.25rem;">🇩🇪</span>
            <div style="flex:1;">
              <div style="font-weight:700;font-size:0.82rem;">Germany</div>
              <div class="mono" style="font-size:0.63rem;color:#22E07A;">Auto-failover armed</div>
            </div>
          </div>
          <div class="phone-card">
            <div class="phone-speed-grid">
              <div><div class="phone-speed-lbl">↓ Download</div><div class="phone-speed-val">Active</div></div>
              <div class="phone-speed-divider"></div>
              <div><div class="phone-speed-lbl">↑ Upload</div><div class="phone-speed-val">Active</div></div>
            </div>
          </div>`
      },
      locations: {
        connected: false,
        dock: "locations",
        html: `
          <div class="phone-topbar">
            <span class="phone-circle-btn">←</span>
            <span style="font-weight:700;font-size:0.88rem;">Locations</span>
            <span class="phone-circle-btn" style="color:#FF6A1A;">+</span>
          </div>
          <div style="display:grid;grid-template-columns:repeat(3,1fr);gap:4px;background:rgba(255,255,255,0.06);padding:4px;border-radius:16px;font-size:0.68rem;text-align:center;">
            <div style="background:rgba(255,106,26,0.28);color:#FFAD78;padding:6px;border-radius:12px;font-weight:700;">Countries</div>
            <div style="padding:6px;color:#9AA5BA;">Fast</div>
            <div style="padding:6px;color:#9AA5BA;">Custom</div>
          </div>
          <div class="phone-row selected">
            <span>🇺🇸 <strong>United States</strong></span>
            <span class="phone-badge">VERIFIED</span>
          </div>
          <div class="phone-row">
            <span>🇬🇧 United Kingdom</span>
            <span class="phone-badge orange">LIVE</span>
          </div>
          <div class="phone-row">
            <span>🇩🇪 Germany</span>
            <span class="phone-badge">VERIFIED</span>
          </div>
          <div class="phone-row">
            <span>🇸🇬 Singapore</span>
            <span class="phone-badge orange">LIVE</span>
          </div>
          <div class="phone-ad-slot">
            <span style="font-weight:800;">AD</span>
            <span>Inline Banner Slot</span>
          </div>
          <div class="phone-row">
            <span>🇯🇵 Japan</span>
            <span class="phone-badge">VERIFIED</span>
          </div>
          <div class="phone-row">
            <span>🇳🇱 Netherlands</span>
            <span class="phone-badge orange">LIVE</span>
          </div>`
      },
      stats: {
        connected: true,
        dock: "stats",
        html: `
          <div style="text-align:center;font-weight:800;font-size:0.95rem;margin-bottom:8px;">Stats</div>
          <div class="phone-card emerald-border">
            <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:6px;">
              <span style="font-weight:700;font-size:0.78rem;">Current Session</span>
              <span class="phone-badge mono">04:18</span>
            </div>
            <svg class="phone-mini-chart" viewBox="0 0 240 76" preserveAspectRatio="none">
              <defs>
                <linearGradient id="dlFill" x1="0" y1="0" x2="0" y2="1">
                  <stop offset="0%" stop-color="#22E07A" stop-opacity="0.34"/>
                  <stop offset="100%" stop-color="#22E07A" stop-opacity="0"/>
                </linearGradient>
              </defs>
              <line x1="0" y1="20" x2="240" y2="20" stroke="rgba(255,255,255,0.08)" stroke-width="1"/>
              <line x1="0" y1="48" x2="240" y2="48" stroke="rgba(255,255,255,0.08)" stroke-width="1"/>
              <path d="M0 64 L32 52 L64 56 L96 30 L128 38 L160 18 L192 28 L224 14 L240 20 L240 76 L0 76 Z" fill="url(#dlFill)"/>
              <path d="M0 64 L32 52 L64 56 L96 30 L128 38 L160 18 L192 28 L224 14 L240 20" fill="none" stroke="#22E07A" stroke-width="2.4" stroke-linecap="round"/>
              <path d="M0 68 L40 62 L80 58 L120 48 L160 52 L200 40 L240 46" fill="none" stroke="#FF6A1A" stroke-width="2" stroke-linecap="round"/>
            </svg>
            <div style="display:grid;grid-template-columns:repeat(4,1fr);gap:4px;font-size:0.62rem;margin-top:8px;">
              <div><div style="color:#9AA5BA;">↓ Down</div><div class="mono" style="color:#22E07A;">Rx</div></div>
              <div><div style="color:#9AA5BA;">↑ Up</div><div class="mono" style="color:#FF6A1A;">Tx</div></div>
              <div><div style="color:#9AA5BA;">TCP</div><div class="mono">Active</div></div>
              <div><div style="color:#9AA5BA;">DNS</div><div class="mono">Cached</div></div>
            </div>
          </div>
          <div class="phone-card" style="display:flex;justify-content:space-between;font-size:0.68rem;">
            <div><div style="color:#9AA5BA;">Original IP</div><div class="mono">Device ISP</div></div>
            <div style="color:#22E07A;font-size:1rem;">→</div>
            <div style="text-align:right;"><div style="color:#9AA5BA;">Exit IP</div><div class="mono" style="color:#22E07A;">Masked</div></div>
          </div>
          <div class="phone-card" style="font-size:0.7rem;color:#9AA5BA;">
            Session history stored locally via Room. Zero dummy entries.
          </div>`
      },
      settings: {
        connected: false,
        dock: "settings",
        html: `
          <div style="text-align:center;font-weight:800;font-size:0.95rem;margin-bottom:8px;">Settings</div>
          <div class="phone-card">
            <div class="phone-row" style="margin-top:0;"><span>Auto Connect</span><span class="phone-toggle on" data-demo-toggle></span></div>
            <div class="phone-row"><span>Protocol</span><span class="mono" style="color:#FF8638;font-size:0.68rem;">Auto ›</span></div>
            <div class="phone-row"><span>Kill Switch</span><span class="phone-toggle" data-demo-toggle></span></div>
          </div>
          <div class="phone-card">
            <div class="phone-row" style="margin-top:0;"><span>Split Tunneling</span><span style="color:#9AA5BA;">App Icons ›</span></div>
            <div class="phone-row"><span>Appearance</span><span class="mono" style="font-size:0.68rem;">System ›</span></div>
            <div class="phone-row"><span>Notifications</span><span class="phone-toggle on" data-demo-toggle></span></div>
          </div>
          <div class="phone-card orange-border" style="display:flex;justify-content:space-between;align-items:center;font-size:0.76rem;">
            <span><strong>Remove Ads</strong><br><span style="font-size:0.63rem;color:#9AA5BA;">One-time Play purchase</span></span>
            <span class="phone-badge orange">PRO</span>
          </div>`
      },
      diagnostics: {
        connected: false,
        dock: "settings",
        html: `
          <div class="phone-topbar">
            <span class="phone-circle-btn">←</span>
            <span style="font-weight:700;font-size:0.86rem;">Diagnostics</span>
            <span style="width:34px;"></span>
          </div>
          <div class="phone-card" style="font-size:0.68rem;">
            <div style="display:flex;justify-content:space-between;padding:4px 0;"><span>Tunnel</span><span class="mono" style="color:#22E07A;">CONNECTED</span></div>
            <div style="display:flex;justify-content:space-between;padding:4px 0;"><span>Android API</span><span class="mono">24 – 37</span></div>
            <div style="display:flex;justify-content:space-between;padding:4px 0;"><span>DNS Engine</span><span class="mono">Parallel UDP</span></div>
            <div style="display:flex;justify-content:space-between;padding:4px 0;"><span>QUIC Fallback</span><span class="mono">ICMP 3/3</span></div>
          </div>
          <div class="phone-card">
            <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:6px;">
              <span style="font-size:0.72rem;font-weight:700;color:#FF6A1A;">Last Connect Log</span>
              <span style="font-size:0.62rem;color:#22E07A;font-weight:700;">Copy · Clear</span>
            </div>
            <div class="phone-log-line">[07:14:02] Net: Wi-Fi · Target: Auto</div>
            <div class="phone-log-line">[07:14:03] Racing 18-worker window…</div>
            <div class="phone-log-line">[07:14:05] DNS race: 1.1.1.1 won</div>
            <div class="phone-log-line">[07:14:05] TUN established (MTU 1400)</div>
            <div class="phone-log-line" style="color:#22E07A;">[07:14:06] OK: Exit verified</div>
          </div>`
      }
    };

    function activate(key) {
      const cfg = screens[key];
      if (!cfg) return;
      screenEl.classList.toggle("is-connected", cfg.connected);
      phoneMount.innerHTML = `<div class="screen-fade">${cfg.html}</div>`;
      phoneMount.querySelectorAll("[data-demo-toggle]").forEach((tg) => {
        tg.addEventListener("click", () => tg.classList.toggle("on"));
      });
      tabBtns.forEach((b) => b.classList.toggle("active", b.getAttribute("data-screen-tab") === key));
      dockBtns.forEach((b) => b.classList.toggle("active", b.getAttribute("data-showcase-dock") === cfg.dock));
    }

    tabBtns.forEach((btn) => {
      btn.addEventListener("click", () => activate(btn.getAttribute("data-screen-tab")));
    });
    dockBtns.forEach((btn) => {
      btn.addEventListener("click", () => activate(btn.getAttribute("data-showcase-dock")));
    });

    activate("home");
  }

  /* 6. Country Directory Renderer (Home preview + Full Locations page) */
  function initCountries() {
    const grid = document.getElementById("countries-grid");
    if (!grid || !window.NOVA_SITE) return;

    const previewOnly = grid.getAttribute("data-preview") === "true";
    const searchInput = document.getElementById("country-search");
    const chipBtns = document.querySelectorAll("[data-region-filter]");
    const countLabel = document.getElementById("country-count-label");
    let activeRegion = "all";

    function render() {
      const q = (searchInput ? searchInput.value : "").trim().toLowerCase();
      let list = window.NOVA_SITE.countries.filter((c) => {
        const regionMatch =
          activeRegion === "all" ||
          (activeRegion === "popular" && c.popular) ||
          (activeRegion === "mea" && (c.region === "Middle East" || c.region === "Africa" || c.region === "Europe & Middle East")) ||
          c.region.toLowerCase().includes(activeRegion);
        const queryMatch =
          !q ||
          c.name.toLowerCase().includes(q) ||
          c.code.toLowerCase().includes(q) ||
          c.region.toLowerCase().includes(q);
        return regionMatch && queryMatch;
      });

      if (previewOnly && !q && activeRegion === "all") {
        list = list.slice(0, 16);
      }

      if (countLabel) {
        countLabel.textContent = `${list.length} ${list.length === 1 ? "location" : "locations"} shown`;
      }

      if (!list.length) {
        grid.innerHTML = `<div class="glass-card" style="grid-column:1/-1;padding:28px;text-align:center;color:var(--text-secondary);">No matching countries found. Try another search term.</div>`;
        return;
      }

      grid.innerHTML = list.map((c) => `
        <div class="glass-card country-card interactive">
          <span class="country-flag" aria-hidden="true">${window.novaFlag(c.code)}</span>
          <div style="min-width:0;flex:1;">
            <div class="country-name">${c.name}</div>
            <div class="country-meta">${c.region} · <span class="mono">${c.code}</span></div>
          </div>
          ${c.popular ? `<span class="pill" style="padding:3px 7px;font-size:0.62rem;">Top</span>` : ""}
        </div>`).join("");
    }

    chipBtns.forEach((btn) => {
      btn.addEventListener("click", () => {
        activeRegion = btn.getAttribute("data-region-filter");
        chipBtns.forEach((b) => b.classList.toggle("active", b === btn));
        render();
      });
    });

    if (searchInput) {
      searchInput.addEventListener("input", render);
    }

    render();
  }

  /* 7. FAQ Accordion + Search */
  function initFaq() {
    const items = document.querySelectorAll(".faq-item");
    if (!items.length) return;
    items.forEach((item) => {
      const btn = item.querySelector(".faq-question");
      const ans = item.querySelector(".faq-answer");
      btn.addEventListener("click", () => {
        const isOpen = item.classList.toggle("open");
        ans.style.maxHeight = isOpen ? ans.scrollHeight + "px" : "0px";
      });
    });

    const faqSearch = document.getElementById("faq-search");
    if (faqSearch) {
      faqSearch.addEventListener("input", () => {
        const q = faqSearch.value.trim().toLowerCase();
        items.forEach((item) => {
          const text = item.textContent.toLowerCase();
          item.style.display = !q || text.includes(q) ? "" : "none";
        });
      });
    }
  }

  /* 8. Live GitHub Release Metadata Loader (graceful fallback to v2.6.0) */
  function initGitHubReleaseMeta() {
    const badge = document.getElementById("gh-latest-tag");
    const sizeEl = document.getElementById("gh-latest-size");
    const dateEl = document.getElementById("gh-latest-date");
    const dlBtn = document.getElementById("gh-direct-apk-btn");
    if (!badge && !dlBtn) return;

    fetch(window.NOVA_SITE.githubApiLatest, { headers: { Accept: "application/vnd.github+json" } })
      .then((res) => (res.ok ? res.json() : null))
      .then((data) => {
        if (!data || !data.tag_name) return;
        if (badge) badge.textContent = data.tag_name;
        if (dateEl && data.published_at) {
          dateEl.textContent = new Date(data.published_at).toLocaleDateString(undefined, {
            year: "numeric",
            month: "short",
            day: "numeric"
          });
        }
        const apk = Array.isArray(data.assets)
          ? data.assets.find((a) => typeof a.name === "string" && a.name.toLowerCase().endsWith(".apk"))
          : null;
        const directUrl = apk && apk.browser_download_url ? apk.browser_download_url : null;
        // Resolve every direct-download button to the real APK asset URL.
        document.querySelectorAll("a.direct-download").forEach((btn) => {
          if (directUrl) btn.href = directUrl;
          else btn.href = window.NOVA_SITE.releasesUrl;
        });
        if (dlBtn && directUrl) dlBtn.href = directUrl;
      })
      .catch(() => {
        // Keep defaults; links fall back to /releases/latest.
      });
  }

  document.addEventListener("DOMContentLoaded", () => {
    initChrome();
    initTheme();
    initReveals();
    initHeroPhone();
    initScreenShowcase();
    initCountries();
    initFaq();
    initGitHubReleaseMeta();
  });
})();
