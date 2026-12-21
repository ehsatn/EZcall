# Confusion matrices

## Rules baseline confusion matrices

### Rules baseline — val

| | Pred spam | Pred ham/other |
|---|---:|---:|
| True spam | 107 | 32 |
| True ham | 11 | 261 |

| True \ Pred | otp | bank | delivery | service | operator | government | personal | promo | phishing | other/invalid |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| otp | 24 | 12 | 1 | 5 | 0 | 0 | 0 | 0 | 0 | 0 |
| bank | 0 | 59 | 1 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| delivery | 0 | 0 | 34 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| service | 0 | 1 | 1 | 26 | 4 | 2 | 0 | 6 | 2 | 0 |
| operator | 0 | 0 | 1 | 0 | 35 | 0 | 0 | 0 | 0 | 0 |
| government | 0 | 1 | 2 | 1 | 0 | 24 | 0 | 0 | 0 | 0 |
| personal | 0 | 4 | 0 | 0 | 0 | 0 | 23 | 3 | 0 | 0 |
| promo | 0 | 7 | 1 | 0 | 0 | 1 | 0 | 58 | 2 | 0 |
| phishing | 2 | 8 | 4 | 2 | 0 | 7 | 0 | 0 | 47 | 0 |

### Rules baseline — test

| | Pred spam | Pred ham/other |
|---|---:|---:|
| True spam | 100 | 42 |
| True ham | 3 | 260 |

| True \ Pred | otp | bank | delivery | service | operator | government | personal | promo | phishing | other/invalid |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| otp | 31 | 1 | 4 | 2 | 3 | 0 | 0 | 0 | 0 | 0 |
| bank | 0 | 57 | 1 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| delivery | 0 | 1 | 33 | 0 | 0 | 0 | 0 | 0 | 1 | 0 |
| service | 0 | 6 | 0 | 29 | 1 | 3 | 2 | 1 | 0 | 0 |
| operator | 1 | 0 | 0 | 0 | 31 | 0 | 0 | 0 | 0 | 0 |
| government | 0 | 1 | 2 | 0 | 0 | 24 | 0 | 0 | 1 | 0 |
| personal | 0 | 1 | 0 | 0 | 0 | 0 | 26 | 0 | 0 | 0 |
| promo | 0 | 6 | 0 | 12 | 2 | 0 | 1 | 47 | 1 | 0 |
| phishing | 0 | 14 | 1 | 1 | 4 | 1 | 0 | 4 | 48 | 0 |

### Rules baseline — adversarial

| | Pred spam | Pred ham/other |
|---|---:|---:|
| True spam | 30 | 2 |
| True ham | 1 | 47 |

| True \ Pred | otp | bank | delivery | service | operator | government | personal | promo | phishing | other/invalid |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| otp | 8 | 1 | 1 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| bank | 0 | 14 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| delivery | 0 | 0 | 6 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| service | 0 | 0 | 0 | 4 | 0 | 0 | 0 | 0 | 0 | 0 |
| operator | 0 | 0 | 0 | 0 | 4 | 0 | 0 | 0 | 0 | 0 |
| government | 0 | 0 | 0 | 0 | 0 | 5 | 0 | 0 | 0 | 0 |
| personal | 0 | 0 | 1 | 0 | 0 | 0 | 3 | 1 | 0 | 0 |
| promo | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 8 | 0 | 0 |
| phishing | 0 | 1 | 0 | 0 | 0 | 1 | 0 | 0 | 22 | 0 |

## TF-IDF + linear confusion matrices

### TF-IDF + linear — test

| | Pred spam | Pred ham/other |
|---|---:|---:|
| True spam | 116 | 26 |
| True ham | 0 | 263 |

| True \ Pred | otp | bank | delivery | service | operator | government | personal | promo | phishing | other/invalid |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| otp | 41 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| bank | 0 | 54 | 3 | 0 | 0 | 0 | 0 | 1 | 0 | 0 |
| delivery | 0 | 0 | 34 | 0 | 0 | 0 | 0 | 0 | 1 | 0 |
| service | 0 | 0 | 0 | 39 | 0 | 1 | 0 | 1 | 1 | 0 |
| operator | 0 | 1 | 0 | 1 | 30 | 0 | 0 | 0 | 0 | 0 |
| government | 0 | 0 | 1 | 0 | 0 | 27 | 0 | 0 | 0 | 0 |
| personal | 0 | 0 | 0 | 0 | 0 | 0 | 27 | 0 | 0 | 0 |
| promo | 0 | 0 | 0 | 1 | 0 | 0 | 1 | 67 | 0 | 0 |
| phishing | 0 | 2 | 0 | 0 | 0 | 0 | 1 | 3 | 67 | 0 |

### TF-IDF + linear — adversarial

| | Pred spam | Pred ham/other |
|---|---:|---:|
| True spam | 28 | 4 |
| True ham | 0 | 48 |

| True \ Pred | otp | bank | delivery | service | operator | government | personal | promo | phishing | other/invalid |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| otp | 10 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| bank | 1 | 13 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| delivery | 0 | 0 | 5 | 0 | 0 | 1 | 0 | 0 | 0 | 0 |
| service | 0 | 0 | 0 | 4 | 0 | 0 | 0 | 0 | 0 | 0 |
| operator | 0 | 0 | 0 | 0 | 4 | 0 | 0 | 0 | 0 | 0 |
| government | 0 | 0 | 0 | 0 | 0 | 5 | 0 | 0 | 0 | 0 |
| personal | 0 | 0 | 0 | 0 | 0 | 0 | 5 | 0 | 0 | 0 |
| promo | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 8 | 0 | 0 |
| phishing | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 24 | 0 |

## Tiny hashed n-gram MLP confusion matrices (PyTorch)

### Tiny hashed MLP — test

| | Pred spam | Pred ham/other |
|---|---:|---:|
| True spam | 118 | 24 |
| True ham | 0 | 263 |

| True \ Pred | otp | bank | delivery | service | operator | government | personal | promo | phishing | other/invalid |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| otp | 40 | 0 | 1 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| bank | 0 | 56 | 2 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| delivery | 0 | 0 | 34 | 0 | 0 | 0 | 0 | 0 | 1 | 0 |
| service | 0 | 0 | 0 | 38 | 0 | 1 | 0 | 1 | 2 | 0 |
| operator | 0 | 1 | 0 | 1 | 30 | 0 | 0 | 0 | 0 | 0 |
| government | 0 | 0 | 1 | 0 | 0 | 26 | 0 | 1 | 0 | 0 |
| personal | 0 | 0 | 0 | 0 | 0 | 0 | 27 | 0 | 0 | 0 |
| promo | 0 | 0 | 0 | 1 | 0 | 0 | 1 | 67 | 0 | 0 |
| phishing | 0 | 2 | 0 | 0 | 0 | 0 | 1 | 3 | 67 | 0 |

### Tiny hashed MLP — adversarial

| | Pred spam | Pred ham/other |
|---|---:|---:|
| True spam | 29 | 3 |
| True ham | 0 | 48 |

| True \ Pred | otp | bank | delivery | service | operator | government | personal | promo | phishing | other/invalid |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| otp | 10 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| bank | 0 | 14 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| delivery | 0 | 0 | 6 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| service | 0 | 0 | 0 | 4 | 0 | 0 | 0 | 0 | 0 | 0 |
| operator | 0 | 0 | 0 | 0 | 4 | 0 | 0 | 0 | 0 | 0 |
| government | 0 | 0 | 0 | 0 | 0 | 5 | 0 | 0 | 0 | 0 |
| personal | 0 | 0 | 0 | 0 | 0 | 0 | 5 | 0 | 0 | 0 |
| promo | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 8 | 0 | 0 |
| phishing | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 24 | 0 |

## E5-small frozen embeddings + logistic regression

### E5-small + linear — test

| | Pred spam | Pred ham/other |
|---|---:|---:|
| True spam | 130 | 12 |
| True ham | 7 | 256 |

| True \ Pred | otp | bank | delivery | service | operator | government | personal | promo | phishing | other/invalid |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| otp | 40 | 0 | 1 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| bank | 0 | 54 | 0 | 0 | 0 | 0 | 0 | 1 | 3 | 0 |
| delivery | 0 | 0 | 34 | 0 | 0 | 0 | 0 | 0 | 1 | 0 |
| service | 0 | 1 | 0 | 39 | 0 | 1 | 0 | 1 | 0 | 0 |
| operator | 1 | 0 | 0 | 0 | 31 | 0 | 0 | 0 | 0 | 0 |
| government | 0 | 1 | 1 | 2 | 0 | 24 | 0 | 0 | 0 | 0 |
| personal | 0 | 0 | 0 | 1 | 0 | 0 | 26 | 0 | 0 | 0 |
| promo | 0 | 0 | 0 | 1 | 0 | 0 | 0 | 68 | 0 | 0 |
| phishing | 0 | 2 | 0 | 1 | 3 | 1 | 0 | 5 | 61 | 0 |

### E5-small + linear — adversarial

| | Pred spam | Pred ham/other |
|---|---:|---:|
| True spam | 29 | 3 |
| True ham | 3 | 45 |

| True \ Pred | otp | bank | delivery | service | operator | government | personal | promo | phishing | other/invalid |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| otp | 9 | 1 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| bank | 0 | 14 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| delivery | 0 | 1 | 5 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| service | 0 | 0 | 0 | 4 | 0 | 0 | 0 | 0 | 0 | 0 |
| operator | 0 | 0 | 0 | 0 | 4 | 0 | 0 | 0 | 0 | 0 |
| government | 0 | 0 | 0 | 0 | 0 | 4 | 0 | 0 | 1 | 0 |
| personal | 0 | 0 | 0 | 0 | 0 | 0 | 4 | 1 | 0 | 0 |
| promo | 0 | 1 | 0 | 0 | 0 | 0 | 0 | 7 | 0 | 0 |
| phishing | 0 | 0 | 0 | 0 | 2 | 0 | 0 | 0 | 22 | 0 |

## Qwen3.5-0.8B (base) confusion matrices

### Qwen3.5-0.8B (base) — test

| | Pred spam | Pred ham/other |
|---|---:|---:|
| True spam | 141 | 1 |
| True ham | 219 | 44 |

| True \ Pred | otp | bank | delivery | service | operator | government | personal | promo | phishing | other/invalid |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| otp | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 1 | 40 | 0 |
| bank | 0 | 14 | 1 | 0 | 4 | 0 | 0 | 14 | 25 | 0 |
| delivery | 0 | 0 | 0 | 0 | 3 | 0 | 0 | 18 | 14 | 0 |
| service | 0 | 0 | 5 | 5 | 6 | 0 | 0 | 13 | 13 | 0 |
| operator | 0 | 0 | 0 | 0 | 2 | 0 | 0 | 20 | 10 | 0 |
| government | 0 | 0 | 1 | 0 | 6 | 1 | 0 | 2 | 18 | 0 |
| personal | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 14 | 13 | 0 |
| promo | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 61 | 8 | 0 |
| phishing | 0 | 0 | 1 | 0 | 2 | 0 | 1 | 40 | 29 | 0 |

### Qwen3.5-0.8B (base) — adversarial

| | Pred spam | Pred ham/other |
|---|---:|---:|
| True spam | 32 | 0 |
| True ham | 41 | 7 |

| True \ Pred | otp | bank | delivery | service | operator | government | personal | promo | phishing | other/invalid |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| otp | 0 | 0 | 0 | 0 | 1 | 0 | 0 | 3 | 6 | 0 |
| bank | 0 | 2 | 0 | 0 | 2 | 0 | 0 | 9 | 1 | 0 |
| delivery | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 4 | 2 | 0 |
| service | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 2 | 2 | 0 |
| operator | 0 | 0 | 0 | 0 | 1 | 0 | 0 | 3 | 0 | 0 |
| government | 0 | 0 | 0 | 1 | 0 | 0 | 0 | 0 | 3 | 1 |
| personal | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 2 | 3 | 0 |
| promo | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 8 | 0 | 0 |
| phishing | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 14 | 8 | 2 |

## Qwen3.5-0.8B (adapter) confusion matrices

### Qwen3.5-0.8B (adapter) — test

| | Pred spam | Pred ham/other |
|---|---:|---:|
| True spam | 136 | 6 |
| True ham | 2 | 261 |

| True \ Pred | otp | bank | delivery | service | operator | government | personal | promo | phishing | other/invalid |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| otp | 41 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| bank | 0 | 57 | 0 | 0 | 1 | 0 | 0 | 0 | 0 | 0 |
| delivery | 1 | 0 | 34 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| service | 1 | 0 | 0 | 39 | 1 | 0 | 0 | 1 | 0 | 0 |
| operator | 0 | 0 | 0 | 0 | 32 | 0 | 0 | 0 | 0 | 0 |
| government | 0 | 0 | 0 | 0 | 0 | 27 | 0 | 0 | 1 | 0 |
| personal | 0 | 0 | 0 | 1 | 0 | 0 | 26 | 0 | 0 | 0 |
| promo | 0 | 0 | 0 | 3 | 0 | 0 | 0 | 66 | 0 | 0 |
| phishing | 0 | 2 | 0 | 1 | 0 | 0 | 0 | 1 | 69 | 0 |

### Qwen3.5-0.8B (adapter) — adversarial

| | Pred spam | Pred ham/other |
|---|---:|---:|
| True spam | 31 | 1 |
| True ham | 0 | 48 |

| True \ Pred | otp | bank | delivery | service | operator | government | personal | promo | phishing | other/invalid |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| otp | 10 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| bank | 0 | 14 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| delivery | 0 | 0 | 6 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| service | 0 | 0 | 0 | 4 | 0 | 0 | 0 | 0 | 0 | 0 |
| operator | 0 | 0 | 0 | 0 | 4 | 0 | 0 | 0 | 0 | 0 |
| government | 0 | 0 | 0 | 0 | 0 | 5 | 0 | 0 | 0 | 0 |
| personal | 0 | 0 | 0 | 0 | 0 | 0 | 5 | 0 | 0 | 0 |
| promo | 0 | 0 | 0 | 1 | 0 | 0 | 0 | 7 | 0 | 0 |
| phishing | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 24 | 0 |
