/* Exact 52-country catalog mirrored from app/src/main/java/com/example/data/VpnCountryCatalog.kt */
window.NOVA_SITE = {
  version: "2.6.1",
  apkSize: "18 MB",
  minAndroid: "Android 7.0+ (API 24)",
  downloadUrl: "https://github.com/ahmad-abdullah-chaudary/nova-vpn/releases/latest",
  releasesUrl: "https://github.com/ahmad-abdullah-chaudary/nova-vpn/releases",
  repoUrl: "https://github.com/ahmad-abdullah-chaudary/nova-vpn",
  issuesUrl: "https://github.com/ahmad-abdullah-chaudary/nova-vpn/issues",
  githubApiLatest: "https://api.github.com/repos/ahmad-abdullah-chaudary/nova-vpn/releases/latest",
  countries: [
    // Popular
    { code: "US", name: "United States", region: "Americas", popular: true },
    { code: "GB", name: "United Kingdom", region: "Europe", popular: true },
    { code: "DE", name: "Germany", region: "Europe", popular: true },
    { code: "CA", name: "Canada", region: "Americas", popular: true },
    { code: "SG", name: "Singapore", region: "Asia-Pacific", popular: true },
    { code: "NL", name: "Netherlands", region: "Europe", popular: true },
    { code: "JP", name: "Japan", region: "Asia-Pacific", popular: true },
    { code: "FR", name: "France", region: "Europe", popular: true },

    // Europe
    { code: "CH", name: "Switzerland", region: "Europe", popular: false },
    { code: "SE", name: "Sweden", region: "Europe", popular: false },
    { code: "NO", name: "Norway", region: "Europe", popular: false },
    { code: "FI", name: "Finland", region: "Europe", popular: false },
    { code: "DK", name: "Denmark", region: "Europe", popular: false },
    { code: "IE", name: "Ireland", region: "Europe", popular: false },
    { code: "AT", name: "Austria", region: "Europe", popular: false },
    { code: "BE", name: "Belgium", region: "Europe", popular: false },
    { code: "ES", name: "Spain", region: "Europe", popular: false },
    { code: "IT", name: "Italy", region: "Europe", popular: false },
    { code: "PT", name: "Portugal", region: "Europe", popular: false },
    { code: "PL", name: "Poland", region: "Europe", popular: false },
    { code: "CZ", name: "Czechia", region: "Europe", popular: false },
    { code: "RO", name: "Romania", region: "Europe", popular: false },
    { code: "HU", name: "Hungary", region: "Europe", popular: false },
    { code: "BG", name: "Bulgaria", region: "Europe", popular: false },
    { code: "UA", name: "Ukraine", region: "Europe", popular: false },
    { code: "GR", name: "Greece", region: "Europe", popular: false },
    { code: "RU", name: "Russia", region: "Europe", popular: false },
    { code: "TR", name: "Turkey", region: "Europe & Middle East", popular: false },

    // Asia-Pacific
    { code: "IN", name: "India", region: "Asia-Pacific", popular: false },
    { code: "PK", name: "Pakistan", region: "Asia-Pacific", popular: false },
    { code: "BD", name: "Bangladesh", region: "Asia-Pacific", popular: false },
    { code: "KR", name: "South Korea", region: "Asia-Pacific", popular: false },
    { code: "HK", name: "Hong Kong", region: "Asia-Pacific", popular: false },
    { code: "TW", name: "Taiwan", region: "Asia-Pacific", popular: false },
    { code: "MY", name: "Malaysia", region: "Asia-Pacific", popular: false },
    { code: "TH", name: "Thailand", region: "Asia-Pacific", popular: false },
    { code: "ID", name: "Indonesia", region: "Asia-Pacific", popular: false },
    { code: "VN", name: "Vietnam", region: "Asia-Pacific", popular: false },
    { code: "PH", name: "Philippines", region: "Asia-Pacific", popular: false },
    { code: "AU", name: "Australia", region: "Asia-Pacific", popular: false },
    { code: "NZ", name: "New Zealand", region: "Asia-Pacific", popular: false },

    // Middle East & Africa
    { code: "AE", name: "United Arab Emirates", region: "Middle East", popular: false },
    { code: "SA", name: "Saudi Arabia", region: "Middle East", popular: false },
    { code: "IL", name: "Israel", region: "Middle East", popular: false },
    { code: "ZA", name: "South Africa", region: "Africa", popular: false },
    { code: "EG", name: "Egypt", region: "Africa", popular: false },
    { code: "NG", name: "Nigeria", region: "Africa", popular: false },

    // Americas
    { code: "BR", name: "Brazil", region: "Americas", popular: false },
    { code: "MX", name: "Mexico", region: "Americas", popular: false },
    { code: "AR", name: "Argentina", region: "Americas", popular: false },
    { code: "CO", name: "Colombia", region: "Americas", popular: false },
    { code: "CL", name: "Chile", region: "Americas", popular: false }
  ]
};

window.novaFlag = function (code) {
  if (!code || code.length !== 2) return "🌐";
  const upper = code.toUpperCase();
  return String.fromCodePoint(
    127397 + upper.charCodeAt(0),
    127397 + upper.charCodeAt(1)
  );
};
