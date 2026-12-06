#!/usr/bin/env node
// Generates remote/mod-ranking.json from DeterMination-Wind/mindustry-mod-index.
//
// Hybrid v2 algorithm ("maintenance-first + recent-momentum"):
//   - Zero-anchored log normalization (dead zeros always map to 0.0)
//   - Active maintenance: 60d release freshness + burst-smoothed 13w commits (active truncation fix)
//     + 90d release cadence + mature v160 stable protection for proven high-star mods
//   - Recent momentum (freshness): relative growth rate + absolute delta (with release & churn damping)
//     + 28d star velocity without short-window inflation
//   - Community adoption (popularity): stars + churn-adjusted downloads + Empirical-Bayes star affinity
//   - Real compatibility: verified from latest release (incl. pre-release) mod.(h)json minGameVersion

import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..', '..');
const CONFIG_PATH = resolve(HERE, 'config.json');
const FETCH_TIMEOUT_MS = 60_000;
const DAY_MS = 86_400_000;

const FETCH_MIRRORS = [
  (url) => url,
  (url) => `https://gh-proxy.net/${url}`,
  (url) => `https://ghfast.top/${url}`,
  (url) => `https://gh.llkk.cc/${url}`,
];

function numberOr(value, fallback) {
  const number = Number(value);
  return Number.isFinite(number) ? number : fallback;
}

function repoKey(repo) {
  return String(repo ?? '').trim().toLowerCase();
}

function clamp01(value) {
  return Math.max(0, Math.min(1, value));
}

function normLog(value, scale) {
  const x = numberOr(value, 0);
  const s = Math.max(1e-9, numberOr(scale, 1));
  if (x <= 0) return 0;
  return clamp01(Math.log1p(x) / Math.log1p(s));
}

function parseVersion(value) {
  const match = /^v?(\d+)(?:\.(\d+))?/i.exec(String(value ?? '').trim());
  if (!match) return null;
  return [Number(match[1]), Number(match[2] ?? 0)];
}

function compareVersions(left, right) {
  if (left[0] !== right[0]) return left[0] - right[0];
  return left[1] - right[1];
}

function latestStableVersion(versions) {
  for (const release of Array.isArray(versions?.releases) ? versions.releases : []) {
    const parsed = parseVersion(release?.tag_name);
    if (parsed) return parsed;
  }
  return null;
}

function supportsVersion(ranges, latest) {
  if (!Array.isArray(ranges) || latest == null) return false;
  return ranges.some((range) => {
    const from = parseVersion(range?.from);
    const to = parseVersion(range?.to);
    return from != null && to != null
      && compareVersions(from, latest) <= 0
      && compareVersions(latest, to) <= 0;
  });
}

function daysSince(iso, now) {
  if (!iso) return null;
  const time = Date.parse(iso);
  return Number.isFinite(time) ? Math.max(0, (now - time) / DAY_MS) : null;
}

function round(value) {
  return Math.round(value * 10_000) / 10_000;
}

async function loadConfig() {
  const config = JSON.parse(await readFile(CONFIG_PATH, 'utf8'));
  const weights = config.weights ?? {};
  const sum = ['popularity', 'activity', 'freshness', 'compatibility']
    .reduce((total, key) => total + numberOr(weights[key], 0), 0);
  if (Math.abs(sum - 1) > 0.0001) {
    throw new Error(`weights must sum to 1.0, got ${sum}`);
  }
  return config;
}

async function fetchJson(url, label) {
  let lastError = null;
  for (const mirror of FETCH_MIRRORS) {
    const candidate = mirror(url);
    try {
      const response = await fetch(candidate, {
        headers: { 'User-Agent': 'Xenon-mod-ranking/2' },
        signal: AbortSignal.timeout(FETCH_TIMEOUT_MS),
      });
      if (!response.ok) {
        throw new Error(`HTTP ${response.status}`);
      }
      return await response.json();
    } catch (error) {
      lastError = error;
      if (candidate !== url) {
        console.warn(`${label}: retrying through ${candidate.split('/')[2]}`);
      }
    }
  }
  throw new Error(`${label}: ${lastError instanceof Error ? lastError.message : lastError}`);
}

async function readJson(path) {
  return JSON.parse(await readFile(path, 'utf8'));
}

async function loadInputs(config) {
  const inputDir = process.env.MOD_RANKING_INPUT_DIR;
  if (inputDir) {
    const directory = resolve(inputDir);
    return await Promise.all([
      readJson(resolve(directory, 'index-full.json')),
      readJson(resolve(directory, 'repo-created.json')),
      readJson(resolve(directory, 'commit-stats.json')),
      readJson(resolve(directory, 'versions.json')),
    ]);
  }
  return await Promise.all([
    fetchJson(config.source.index, 'mod index'),
    fetchJson(config.source.repoCreated, 'repo-created'),
    fetchJson(config.source.commitStats, 'commit stats'),
    fetchJson(config.source.versions, 'mindustry versions'),
  ]);
}

function commitStatsMap(commitStats) {
  const map = new Map();
  for (const [repo, weeks] of Object.entries(commitStats?.stats ?? {})) {
    const key = repoKey(repo);
    if (!map.has(key)) map.set(key, weeks);
  }
  return map;
}

/** Burst-smoothed commit consistency over the last N weeks with active-truncation compensation. */
function computeCommitConsistency(weeks, windowWeeks, weeklyCap, decay) {
  if (!Array.isArray(weeks) || weeks.length === 0) return 0;
  const slice = weeks.slice(Math.max(0, weeks.length - windowWeeks));
  const len = slice.length;
  if (len === 0) return 0;
  let activeWeeks = 0;
  let totalCommits = 0;
  let weightedSum = 0;
  for (let i = 0; i < len; i += 1) {
    const c = Math.max(0, numberOr(slice[i], 0));
    if (c > 0) activeWeeks += 1;
    totalCommits += c;
    const ageWeeks = (len - 1) - i;
    weightedSum += Math.pow(decay, ageWeeks) * Math.min(c, weeklyCap);
  }
  const recent2w = (len >= 2 ? Math.max(0, numberOr(slice[len - 2], 0)) : 0)
    + Math.max(0, numberOr(slice[len - 1], 0));
  const activeRatio = activeWeeks / windowWeeks;
  let consistency = 0.5 * activeRatio + 0.5 * normLog(weightedSum, 120);
  // Compensate GraphQL history(first: 100) truncation only when actively committing in last 2 weeks
  if (totalCommits >= 95 && activeWeeks < 8 && recent2w > 0) {
    consistency = Math.max(consistency, 0.88);
  }
  return clamp01(consistency);
}

function addBadge(badges, badge) {
  if (badge && !badges.includes(badge)) badges.push(badge);
}

function sameContent(next, previous) {
  if (previous == null || typeof previous !== 'object') return false;
  const strip = (value) => {
    const { generatedAt: _ignored, ...rest } = value;
    return JSON.stringify(rest);
  };
  return strip(next) === strip(previous);
}

function buildRow(mod, config, commitsByRepo, latestVersion, now) {
  const key = repoKey(mod?.repo);
  const stars = Math.max(0, numberOr(mod?.stars, 0));
  const downloads = Math.max(0, numberOr(mod?.totalDownloads, 0));
  const releaseCount = Math.max(0, numberOr(mod?.releaseCount, 0));

  const releaseUpdatedAt = mod?.releaseUpdatedAt ?? null;
  const releaseDays = daysSince(releaseUpdatedAt, now);

  // Compatibility first so mature v160 stable protection can use verified latestCompatible
  let compatibility;
  if (typeof mod?.compatibilityScore === 'number' && Number.isFinite(mod.compatibilityScore)) {
    compatibility = clamp01(mod.compatibilityScore);
  } else {
    compatibility = supportsVersion(mod?.gameVersionRanges, latestVersion)
      ? 1
      : numberOr(config.compatibility?.unsupportedScore, 0.45);
  }
  const latestCompatible = typeof mod?.latestCompatible === 'boolean'
    ? mod.latestCompatible
    : (compatibility >= 1 && latestVersion != null);
  const prereleaseCompatible = Boolean(mod?.prereleaseCompatible) && !latestCompatible;
  const hasValidAsset = mod?.latestRelease
    ? numberOr(mod.latestRelease.assetSize, 0) > 0
    : releaseUpdatedAt != null;

  // Discount auto-updater / ultra-high-churn release inflation
  const momCfg = config.momentum ?? {};
  const churnThreshold = numberOr(momCfg.churnThresholdReleases, 150);
  const churnAlpha = Math.max(0, numberOr(momCfg.churnDampingAlpha, 0.45));
  const churnFactor = releaseCount > churnThreshold
    ? 1 / (1 + churnAlpha * Math.log1p((releaseCount - churnThreshold) / 80))
    : 1;

  // 1. Active Maintenance (components.activity)
  const actCfg = config.activity ?? {};
  const halfLife = Math.max(1, numberOr(actCfg.releaseHalfLifeDays, 60));
  const releaseFreshness = releaseDays == null ? 0 : Math.pow(2, -releaseDays / halfLife);
  const commitConsistency = computeCommitConsistency(
    commitsByRepo.get(key),
    Math.max(1, numberOr(actCfg.commitWindowWeeks, 13)),
    Math.max(1, numberOr(actCfg.commitWeeklyCap, 25)),
    clamp01(numberOr(actCfg.commitDecay, 0.9)),
  );
  const releaseDays90 = Math.max(0, numberOr(mod?.releaseDays90d, 0));
  const releaseCadence = normLog(releaseDays90, Math.max(1, numberOr(actCfg.releaseDays90Cap, 6)));

  let activity = clamp01(
    numberOr(actCfg.releaseFreshnessWeight, 0.45) * releaseFreshness
      + numberOr(actCfg.commitConsistencyWeight, 0.35) * commitConsistency
      + numberOr(actCfg.releaseCadenceWeight, 0.2) * releaseCadence,
  );

  // Mature v160 stable protection for proven high-star mods that don't need frequent hotfixes
  const matureMinStars = numberOr(actCfg.matureStableMinStars, 50);
  const matureMinDays = numberOr(actCfg.matureStableMinDays, 45);
  const matureHalfLife = Math.max(1, numberOr(actCfg.matureStableHalfLifeDays, 150));
  if (latestCompatible && stars >= matureMinStars && releaseDays != null && releaseDays >= matureMinDays) {
    const matureFreshness = Math.pow(2, -releaseDays / matureHalfLife);
    activity = clamp01(Math.max(activity, 0.72 * matureFreshness + 0.15 * commitConsistency));
  }

  // 2. Recent Momentum (components.freshness): relative growth rate + absolute delta + 28d star velocity
  const spanDays = Math.max(0, numberOr(mod?.historySpanDays28d, 0));
  const releaseDays28 = Math.max(0, numberOr(mod?.releaseDays28d, 0));
  let freshness;
  if (spanDays >= 1 && mod?.downloads28d != null) {
    const alpha = Math.max(0, numberOr(momCfg.releaseDampingAlpha, 0.5));
    const damping = 1 + alpha * Math.log1p(Math.max(0, releaseDays28 - 1));
    const effectiveDlSpan = Math.max(spanDays, numberOr(momCfg.minDownloadSpanDays, 3));
    const effectiveStarSpan = Math.max(spanDays, numberOr(momCfg.minStarSpanDays, 28));

    const effectiveDownloads = Math.max(0, numberOr(mod.downloads28d, 0)) * churnFactor;
    const normDailyDownloads = (effectiveDownloads / damping) / effectiveDlSpan;
    const absMom = normLog(normDailyDownloads, numberOr(momCfg.dailyDownloadsScale, 150));
    const relPer1kPerDay = (normDailyDownloads / (downloads + 1000)) * 1000;
    const relMom = normLog(relPer1kPerDay, numberOr(momCfg.relativeDownloadsPer1kScale, 10));
    const dlMom = numberOr(momCfg.absoluteDownloadShare, 0.45) * absMom
      + numberOr(momCfg.relativeDownloadShare, 0.55) * relMom;

    const monthlyStars = (28 * Math.max(0, numberOr(mod?.stars28d, 0))) / effectiveStarSpan;
    const starMom = normLog(monthlyStars, numberOr(momCfg.monthlyStarsScale, 8));

    freshness = clamp01(
      numberOr(momCfg.downloadWeight, 0.8) * dlMom
        + numberOr(momCfg.starWeight, 0.2) * starMom,
    );
  } else {
    const damping = 1 + 0.5 * Math.log1p(Math.max(0, releaseDays28 - 1));
    const organicProxy = releaseDays == null ? 0 : normLog((downloads * churnFactor) / Math.max(1, releaseCount) / damping, 15000);
    freshness = clamp01(0.6 * releaseFreshness + 0.4 * organicProxy);
  }

  // 3. Community Adoption & Quality Affinity (components.popularity)
  const popCfg = config.popularity ?? {};
  const priorWeight = Math.max(1, numberOr(popCfg.affinityPriorWeight, 2000));
  const priorRate = Math.max(0, numberOr(popCfg.affinityPriorRate, 0.0015));
  const ebAffinityPer1k = 1000 * ((stars + priorWeight * priorRate) / (downloads + priorWeight));
  const popularity = clamp01(
    numberOr(popCfg.starsWeight, 0.4) * normLog(stars, numberOr(popCfg.starsScale, 150))
      + numberOr(popCfg.downloadsWeight, 0.2) * normLog(downloads * churnFactor, numberOr(popCfg.downloadsScale, 120000))
      + numberOr(popCfg.affinityWeight, 0.4) * normLog(ebAffinityPer1k, numberOr(popCfg.affinityScalePer1k, 5)),
  );

  const weights = config.weights;
  const score = clamp01(
    numberOr(weights.popularity, 0.15) * popularity
      + numberOr(weights.activity, 0.4) * activity
      + numberOr(weights.freshness, 0.25) * freshness
      + numberOr(weights.compatibility, 0.2) * compatibility,
  );

  const heatRank = Math.max(1, numberOr(mod?.ranks?.heat, Number.MAX_SAFE_INTEGER));

  return {
    repo: String(mod?.repo ?? '').trim(),
    key,
    stars,
    downloads,
    releaseDays,
    hasValidAsset,
    latestCompatible,
    prereleaseCompatible,
    heatRank,
    components: {
      popularity,
      activity,
      freshness,
      compatibility,
    },
    score,
    rank: 0,
    popularRank: 0,
  };
}

function badgesFor(row, config) {
  const badges = [];
  const owner = row.key.includes('/') ? row.key.slice(0, row.key.indexOf('/')) : '';
  const officialOwners = Array.isArray(config.officialOwners)
    ? config.officialOwners.map((value) => String(value).toLowerCase())
    : [];
  if (owner && officialOwners.includes(owner)) addBadge(badges, 'official');

  const bundles = config.badges?.bundles ?? {};
  for (const [repo, badge] of Object.entries(bundles)) {
    if (repoKey(repo) === row.key) addBadge(badges, String(badge));
  }
  if (row.latestCompatible) addBadge(badges, 'latest-compatible');
  else if (row.prereleaseCompatible) addBadge(badges, 'prerelease-compatible');
  return badges;
}

async function main() {
  const config = await loadConfig();
  const [index, _repoCreated, commitStats, versions] = await loadInputs(config);

  const mods = Array.isArray(index?.mods) ? index.mods : [];
  if (mods.length === 0) throw new Error('mod index returned no mods');

  const latestVersion = latestStableVersion(versions);
  const latestVersionText = latestVersion == null
    ? (index?.latestGameVersion ?? null)
    : `${latestVersion[0]}.${latestVersion[1]}`;
  const commitsByRepo = commitStatsMap(commitStats);
  const now = Date.now();

  const rows = mods.map((mod) => buildRow(mod, config, commitsByRepo, latestVersion, now));

  const elig = config.eligibility ?? {};
  const minStars = numberOr(elig.minStars, 10);
  const minDownloads = numberOr(elig.minDownloads, 1000);
  const minStarsOverride = numberOr(elig.minStarsOverride, 20);
  const maxDaysSinceRelease = numberOr(elig.maxDaysSinceRelease, 270);
  const minCompatibility = numberOr(elig.minCompatibility, 0.45);
  const requireValidAsset = elig.requireValidAsset !== false;

  for (const row of rows) {
    row.eligible = row.stars >= minStars
      && (row.downloads >= minDownloads || row.stars >= minStarsOverride)
      && row.releaseDays != null
      && row.releaseDays <= maxDaysSinceRelease
      && (!requireValidAsset || row.hasValidAsset)
      && row.components.compatibility >= minCompatibility;
  }

  const ranked = rows
    .filter((row) => row.eligible)
    .sort((left, right) => right.score - left.score
      || right.components.activity - left.components.activity
      || left.key.localeCompare(right.key));
  ranked.forEach((row, idx) => { row.rank = idx + 1; });

  const popular = [...rows].sort((left, right) => left.heatRank - right.heatRank
    || right.score - left.score
    || left.key.localeCompare(right.key));
  popular.forEach((row, idx) => { row.popularRank = idx + 1; });

  const ordered = [
    ...ranked,
    ...rows
      .filter((row) => !row.eligible)
      .sort((left, right) => right.score - left.score || left.key.localeCompare(right.key)),
  ];

  const entries = ordered.map((row) => ({
    repo: row.repo,
    rank: row.rank,
    score: round(row.score),
    popularRank: row.popularRank,
    downloads: row.downloads,
    stars: row.stars,
    components: {
      popularity: round(row.components.popularity),
      activity: round(row.components.activity),
      freshness: round(row.components.freshness),
      compatibility: round(row.components.compatibility),
    },
    badges: badgesFor(row, config),
  }));

  const weights = config.weights;
  const output = {
    formatVersion: numberOr(config.formatVersion, 1),
    methodology: {
      name: 'Xenon daily recommendation v2',
      axis: 'maintenance-first + recent-momentum',
      latestGameVersion: latestVersionText,
      weights: {
        popularity: numberOr(weights.popularity, 0.15),
        activity: numberOr(weights.activity, 0.4),
        freshness: numberOr(weights.freshness, 0.25),
        compatibility: numberOr(weights.compatibility, 0.2),
      },
      activity: config.activity,
      momentum: config.momentum,
      eligibility: {
        minStars,
        minDownloads,
        minStarsOverride,
        maxDaysSinceRelease,
        minCompatibility,
      },
      source: config.source,
    },
    entries,
  };

  const outputPath = resolve(ROOT, config.output ?? 'remote/mod-ranking.json');
  let generatedAt = new Date().toISOString();
  try {
    const previous = JSON.parse(await readFile(outputPath, 'utf8'));
    if (sameContent(output, previous)) {
      generatedAt = String(previous.generatedAt ?? generatedAt);
    }
  } catch {
    // First run or unreadable previous file.
  }

  const document = {
    formatVersion: output.formatVersion,
    generatedAt,
    methodology: output.methodology,
    entries: output.entries,
  };
  await mkdir(dirname(outputPath), { recursive: true });
  await writeFile(outputPath, `${JSON.stringify(document, null, 2)}\n`, 'utf8');

  const top = entries.filter((entry) => entry.rank > 0).slice(0, 10);
  console.log(`Wrote ${entries.length} entries (${ranked.length} eligible) to ${outputPath}`);
  console.log(`Latest game version: ${latestVersionText ?? 'unknown'}`);
  for (const entry of top) {
    console.log(`  #${entry.rank} ${entry.repo} score=${entry.score} badges=[${entry.badges.join(',')}]`);
  }
}

main().catch((error) => {
  console.error(error instanceof Error ? error.stack ?? error.message : error);
  process.exitCode = 1;
});
