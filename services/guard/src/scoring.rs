//! Bayesian-smoothed, time-decayed spam scoring.

/// Tunable scoring parameters. Defaults live in `ScoringParams::default`.
#[derive(Clone, Copy, Debug)]
pub struct ScoringParams {
    /// Beta prior pseudo-count for spam (default 2.0).
    pub prior_spam: f64,
    /// Beta prior pseudo-count for not_spam (default 8.0, prior mean 0.2).
    pub prior_not_spam: f64,
    /// Half-life of a report's weight in seconds (default 30 days).
    pub half_life_secs: f64,
}

impl Default for ScoringParams {
    fn default() -> Self {
        Self {
            prior_spam: 2.0,
            prior_not_spam: 8.0,
            half_life_secs: 30.0 * 86_400.0,
        }
    }
}

impl ScoringParams {
    pub fn validate(&self) -> Result<(), String> {
        if !self.prior_spam.is_finite() || self.prior_spam < 0.0 {
            return Err("prior_spam must be a finite non-negative number".into());
        }
        if !self.prior_not_spam.is_finite() || self.prior_not_spam < 0.0 {
            return Err("prior_not_spam must be a finite non-negative number".into());
        }
        if self.prior_spam + self.prior_not_spam <= 0.0 {
            return Err("prior_spam + prior_not_spam must be positive".into());
        }
        if !self.half_life_secs.is_finite() || self.half_life_secs <= 0.0 {
            return Err("half_life_secs must be a finite positive number".into());
        }
        Ok(())
    }
}

/// Decay a stored weight forward to `now` (unix seconds).
pub fn decay_weight(weight: f64, last_at: i64, now: i64, half_life_secs: f64) -> f64 {
    if weight <= 0.0 || last_at <= 0 {
        return 0.0;
    }
    let elapsed = (now - last_at).max(0) as f64;
    if elapsed <= 0.0 {
        return weight;
    }
    weight * 0.5_f64.powf(elapsed / half_life_secs)
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Score {
    pub score: f64,
    pub confidence: f64,
}

pub fn round4(value: f64) -> f64 {
    let v = (value * 10_000.0).round() / 10_000.0;
    if v.is_finite() {
        v.clamp(0.0, 1.0)
    } else {
        0.0
    }
}

/// Compute the posterior spam probability and confidence.
///
/// `spam_weight` / `not_spam_weight` are stored at `last_at`; they are decayed to
/// `now` before applying the Beta prior. `last_at <= 0` means there is no report
/// aggregate at all and returns `(0, 0)`. Otherwise even when decayed weights
/// are zero the score stays at the prior mean with confidence 0, avoiding a
/// discontinuity when old evidence decays away.
pub fn compute_score(
    spam_weight: f64,
    not_spam_weight: f64,
    last_at: i64,
    now: i64,
    params: &ScoringParams,
) -> Score {
    if last_at <= 0 {
        return Score {
            score: 0.0,
            confidence: 0.0,
        };
    }
    let s = decay_weight(spam_weight, last_at, now, params.half_life_secs);
    let n = decay_weight(not_spam_weight, last_at, now, params.half_life_secs);
    let total = s + n;
    let prior_total = params.prior_spam + params.prior_not_spam;
    let score = (s + params.prior_spam) / (total + prior_total);
    let confidence = total / (total + prior_total);
    Score {
        score: round4(score),
        confidence: round4(confidence),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn no_aggregate_scores_zero_but_zero_weight_aggregate_stays_continuous() {
        let p = ScoringParams::default();
        // No aggregate (last_at == 0): unknown / directory-only entries.
        assert_eq!(
            compute_score(0.0, 0.0, 0, 200, &p),
            Score {
                score: 0.0,
                confidence: 0.0
            }
        );
        // An aggregate that once had reports but decayed to zero weight: prior mean, zero confidence.
        let prior_mean = round4(p.prior_spam / (p.prior_spam + p.prior_not_spam));
        assert_eq!(
            compute_score(0.0, 0.0, 100, 200, &p),
            Score {
                score: prior_mean,
                confidence: 0.0
            }
        );
        // Tiny positive weights approach the prior mean continuously.
        let tiny = compute_score(1e-12, 0.0, 100, 100, &p);
        assert_eq!(tiny.score, prior_mean);
        assert_eq!(
            compute_score(1.0, 0.0, 100, 100, &p),
            Score {
                score: round4(3.0 / 11.0),
                confidence: round4(1.0 / 11.0)
            }
        );
    }

    #[test]
    fn bayesian_smoothing_moves_toward_evidence() {
        let p = ScoringParams::default();
        let one_spam = compute_score(1.0, 0.0, 1000, 1000, &p);
        let ten_spam = compute_score(10.0, 0.0, 1000, 1000, &p);
        assert!(ten_spam.score > one_spam.score);
        assert!(ten_spam.confidence > one_spam.confidence);
        assert!(ten_spam.score < 1.0);
        // Equal spam/not_spam evidence is pulled toward the 0.2 prior mean.
        let conflicted = compute_score(3.0, 3.0, 1000, 1000, &p);
        assert_eq!(conflicted.score, round4(5.0 / 16.0));
        let clean = compute_score(0.0, 5.0, 1000, 1000, &p);
        assert_eq!(clean.score, round4(2.0 / 15.0));
        assert!(clean.score < conflicted.score);
    }

    #[test]
    fn half_life_halves_weight() {
        let p = ScoringParams::default();
        let half = p.half_life_secs as i64;
        let at_t0 = compute_score(4.0, 1.0, 1_000, 1_000, &p);
        let after_half = compute_score(4.0, 1.0, 1_000, 1_000 + half, &p);
        // At one half-life both weights halve: decays toward prior 0.2.
        assert!(after_half.confidence < at_t0.confidence);
        let decayed = decay_weight(4.0, 1_000, 1_000 + half, p.half_life_secs);
        assert!((decayed - 2.0).abs() < 1e-9);
        // Negative elapsed clock skew is clamped to no decay.
        assert_eq!(decay_weight(4.0, 1_000, 900, p.half_life_secs), 4.0);
    }

    #[test]
    fn params_validate() {
        assert!(ScoringParams::default().validate().is_ok());
        assert!(ScoringParams {
            prior_spam: 0.0,
            prior_not_spam: 0.0,
            ..Default::default()
        }
        .validate()
        .is_err());
        assert!(ScoringParams {
            half_life_secs: 0.0,
            ..Default::default()
        }
        .validate()
        .is_err());
        assert!(ScoringParams {
            half_life_secs: f64::NAN,
            ..Default::default()
        }
        .validate()
        .is_err());
    }
}
