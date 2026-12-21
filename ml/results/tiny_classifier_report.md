# EZcall tiny hashed-embedding classifier report

Compact on-device candidate: hashed word/char n-gram bag -> embedding bag (weighted mean) -> tanh hidden layer -> shared spam head + 9-way category head. Trained on the template-disjoint train split; evaluated on held-out test + handcrafted adversarial probes (never trained on).

## Environment and model

- Backend: pure NumPy fallback (torch unavailable (ModuleNotFoundError: No module named 'torch'))
- Parameters: **1,049,962** | artifact: **3,893,799 bytes** (3802.5 KiB) | int8 weight estimate: **~1,050,090 bytes**
- Architecture config: buckets=32768, dim=32, hidden=32, max_features_per_doc=160, mask_entities=False, classes=9
- Dataset: 3000 rows, train=2101, test=600; categories={'bank': 513, 'delivery': 342, 'government': 215, 'operator': 257, 'otp': 257, 'personal': 300, 'phishing': 385, 'promo': 430, 'service': 301}
- Training time: 2.94 s; history (val checkpoints): [{'epoch': 3, 'train_loss': 0.5205, 'val_spam_f1': 0.0, 'val_cat_acc': 0.5686, 'val_fp': 42}, {'epoch': 6, 'train_loss': 0.1169, 'val_spam_f1': 0.0, 'val_cat_acc': 0.4281, 'val_fp': 42}, {'epoch': 9, 'train_loss': 0.0794, 'val_spam_f1': 0.0, 'val_cat_acc': 0.4281, 'val_fp': 42}, {'epoch': 12, 'train_loss': 0.066, 'val_spam_f1': 0.0, 'val_cat_acc': 0.2876, 'val_fp': 42}, {'epoch': 15, 'train_loss': 0.06, 'val_spam_f1': 0.0, 'val_cat_acc': 0.2876, 'val_fp': 42}, {'epoch': 18, 'train_loss': 0.0556, 'val_spam_f1': 0.0, 'val_cat_acc': 0.2876, 'val_fp': 42}, {'epoch': 21, 'train_loss': 0.0529, 'val_spam_f1': 0.0, 'val_cat_acc': 0.2876, 'val_fp': 42}, {'epoch': 24, 'train_loss': 0.0506, 'val_spam_f1': 0.0, 'val_cat_acc': 0.2876, 'val_fp': 42}, {'epoch': 25, 'train_loss': 0.0503, 'val_spam_f1': 0.0, 'val_cat_acc': 0.2876, 'val_fp': 42}]
- Python single-message latency: mean 0.1522 ms, p50 0.1510 ms, p95 0.1892 ms

## Held-out test results

- Spam: Precision 100.00% | Recall 75.00% | F1 85.71% | Accuracy 92.83% | TP=129 FP=0 FN=43 TN=428
- Safety: OTP/bank ham false positives **0 / 127** | hard-negative FP **0 / 85** | ham FP by category: {}
- Category: accuracy 28.50%, macro-F1 24.07%

### Test spam confusion matrix

| gold \ pred | ham | spam |
|---|---:|---:|
| ham | 428 | 0 |
| spam | 43 | 129 |

### Per-category metrics (held-out test)

| category | precision | recall | F1 | support |
|---|---:|---:|---:|---:|
| otp | 33.33% | 100.00% | 50.00% | 43 |
| bank | 100.00% | 50.00% | 66.67% | 84 |
| promo | 0.00% | 0.00% | 0.00% | 43 |
| delivery | 50.00% | 50.00% | 50.00% | 86 |
| service | 0.00% | 0.00% | 0.00% | 86 |
| operator | 0.00% | 0.00% | 0.00% | 43 |
| government | 0.00% | 0.00% | 0.00% | 43 |
| personal | 0.00% | 0.00% | 0.00% | 86 |
| phishing | 50.00% | 50.00% | 50.00% | 86 |

### Category confusion matrix (rows=gold, cols=pred)

| gold \ pred | otp | bank | promo | delivery | service | operator | government | personal | phishing |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| otp | 43 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| bank | 0 | 42 | 0 | 0 | 0 | 0 | 42 | 0 | 0 |
| promo | 0 | 0 | 0 | 0 | 43 | 0 | 0 | 0 | 0 |
| delivery | 0 | 0 | 0 | 43 | 0 | 0 | 0 | 0 | 43 |
| service | 43 | 0 | 0 | 0 | 0 | 0 | 43 | 0 | 0 |
| operator | 0 | 0 | 0 | 0 | 43 | 0 | 0 | 0 | 0 |
| government | 43 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| personal | 0 | 0 | 0 | 43 | 43 | 0 | 0 | 0 | 0 |
| phishing | 0 | 0 | 43 | 0 | 0 | 0 | 0 | 0 | 43 |

## Adversarial probes (OTP/bank hard negatives + smishing)

- Spam: Precision 100.00% | Recall 50.00% | F1 66.67% | Accuracy 86.36% | TP=3 FP=0 FN=3 TN=16
- Safety: OTP/bank ham false positives **0 / 11** | hard-negative FP **0 / 16**
- Probe category accuracy: 68.18%
- Probe misses: adv-spam-02 true=spam pred=ham cat=service; adv-spam-05 true=spam pred=ham cat=otp; adv-spam-06 true=spam pred=ham cat=government

## Deployment notes

- Export path: fold the hashed feature lookup + embedding bag + MLP into ONNX (Gather + ReduceMean/Add + Gemm) or TFLite; see `scripts/evaluate_onnx.py` and `README.md`.
- The hash vocabulary is implicit, so no large vocabulary file is needed on-device; only vocabulary constants/hash function and weights.
- Template-disjoint category accuracy is intentionally hard (unseen phrasings); deploy with rules/cascade and gate category changes behind confidence or an optional LLM escalation.

