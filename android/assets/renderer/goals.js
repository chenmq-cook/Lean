/* One effective-dated budget ledger for desktop and Android. Local YYYY-MM-DD keys
 * are valid up to (not including) the next change. No diary rows are generated. */
;(() => {
  'use strict'
  const fields = ['baseline', 'deficit', 'exerciseCredit', 'kcalFuzz', 'kcalLow']
  const record = value => value && typeof value === 'object' && !Array.isArray(value)
  const day = key => typeof key === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(key) &&
    Number.isFinite(Date.parse(key)) && new Date(key).toISOString().slice(0, 10) === key
  function valid(g) {
    return record(g) && fields.every(k => Number.isFinite(g[k]) && Math.abs(g[k]) <= Number.MAX_SAFE_INTEGER &&
      (k === 'deficit' || g[k] >= 0)) && g.exerciseCredit <= 1 && g.kcalLow <= 100
  }
  // History is copy-on-write. Keep only keys in the index, never the profile,
  // body measurements, meals or exercise amounts used for any particular date.
  const index = new WeakMap()
  function at(history, key) {
    if (!record(history) || !day(key)) return null
    let keys = index.get(history)
    if (!keys) {
      keys = Object.keys(history).filter(day).sort()
      index.set(history, keys)
    }
    let lo = 0, hi = keys.length
    while (lo < hi) {
      const m = (lo + hi) >>> 1
      if (keys[m] <= key) lo = m + 1
      else hi = m
    }
    if (!lo) return null // No evidence from before the first known setting.
    const value = history[keys[lo - 1]]
    return valid(value) ? value : null // A damaged change point is a gap, not permission to guess.
  }
  function remember(db, today, g) {
    if (!day(today) || !valid(g)) return false
    const prior = at(db.goalHistory, today)
    if (prior && fields.every(k => g[k] === prior[k])) return false
    const snapshot = {}
    for (const k of fields) snapshot[k] = g[k]
    db.goalHistory = { ...(record(db.goalHistory) ? db.goalHistory : {}), [today]: snapshot }
    return true
  }
  function balance(g, burn, eaten) {
    if (!valid(g)) return { goal: null, baseline: null, burn, credit: null, budget: null, remaining: null, deficit: null }
    const baseline = g.baseline
    const credit = Math.round(burn * g.exerciseCredit)
    const budget = Math.max(0, baseline - g.deficit) + credit
    return { goal: g, baseline, burn, credit, budget, remaining: budget - eaten, deficit: Math.round(baseline + burn - eaten) }
  }
  const api = Object.freeze({ at, remember, balance, valid })
  if (typeof module === 'object' && module.exports) module.exports = api
  else window.LeanGoals = api
})()
