#!/usr/bin/env python3
"""Optional QLoRA/LoRA trainer recipe for small LLM cascade experiments.

NOT executed in this research run: the bare environment has no torch,
transformers, peft, trl, datasets or bitsandbytes and no model weights were
downloaded.  Run in a separate GPU environment after reviewing licenses.

Expected JSONL format (one object per line):
  {"messages":[{"role":"system","content":"..."},
               {"role":"user","content":"SMS text"},
               {"role":"assistant","content":"{\"label\":\"ham\",\"category\":\"otp\"}"}]}

Example:
  python3 configs/train_qlora.py --config configs/qlora_qwen35_08b.json
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", required=True)
    args = parser.parse_args()
    cfg = json.loads(Path(args.config).read_text(encoding="utf-8"))

    try:
        import torch  # type: ignore
        from datasets import load_dataset  # type: ignore
        from peft import LoraConfig, get_peft_model, prepare_model_for_kbit_training  # type: ignore
        from transformers import (  # type: ignore
            AutoModelForCausalLM,
            AutoTokenizer,
            BitsAndBytesConfig,
            DataCollatorForLanguageModeling,
            Trainer,
            TrainingArguments,
        )
    except ImportError as exc:
        raise SystemExit(
            f"Missing optional LLM training dependency: {exc}. Install torch/transformers/peft/datasets/"
            "bitsandbytes in an isolated GPU environment; see README.md."
        )

    base = cfg["base_model"]
    tokenizer = AutoTokenizer.from_pretrained(base, trust_remote_code=cfg.get("trust_remote_code", False))
    if tokenizer.pad_token is None:
        tokenizer.pad_token = tokenizer.eos_token

    bnb_config = None
    if cfg.get("load_in_4bit", True):
        bnb_config = BitsAndBytesConfig(
            load_in_4bit=True,
            bnb_4bit_quant_type=cfg.get("bnb_4bit_quant_type", "nf4"),
            bnb_4bit_compute_dtype=getattr(torch, cfg.get("bnb_4bit_compute_dtype", "bfloat16")),
        )
    model = AutoModelForCausalLM.from_pretrained(
        base,
        quantization_config=bnb_config,
        torch_dtype=torch.bfloat16 if cfg.get("bf16", True) else torch.float32,
        device_map="auto",
        trust_remote_code=cfg.get("trust_remote_code", False),
    )
    if bnb_config is not None:
        model = prepare_model_for_kbit_training(model)
    if cfg.get("gradient_checkpointing", True):
        model.gradient_checkpointing_enable()

    lora_cfg = LoraConfig(
        r=cfg.get("lora_r", 16),
        lora_alpha=cfg.get("lora_alpha", 32),
        lora_dropout=cfg.get("lora_dropout", 0.05),
        bias="none",
        task_type="CAUSAL_LM",
        target_modules=cfg.get("target_modules"),
    )
    model = get_peft_model(model, lora_cfg)
    model.print_trainable_parameters()

    base_dir = Path(args.config).resolve().parent
    train_path = str((base_dir / cfg["train_file"]).resolve())
    eval_path = str((base_dir / cfg["eval_file"]).resolve()) if cfg.get("eval_file") else None

    def format_and_tokenize(example):
        text = tokenizer.apply_chat_template(example["messages"], tokenize=False, add_generation_prompt=False)
        return tokenizer(text, truncation=True, max_length=cfg.get("max_seq_len", 512))

    data = load_dataset("json", data_files={"train": train_path, **({"validation": eval_path} if eval_path else {})})
    tokenized = data.map(format_and_tokenize, remove_columns=data["train"].column_names)
    collator = DataCollatorForLanguageModeling(tokenizer=tokenizer, mlm=False)

    out_dir = str((base_dir / cfg["output_dir"]).resolve())
    training_args = TrainingArguments(
        output_dir=out_dir,
        num_train_epochs=cfg.get("epochs", 3),
        learning_rate=cfg.get("learning_rate", 2e-4),
        lr_scheduler_type=cfg.get("lr_scheduler", "cosine"),
        warmup_ratio=cfg.get("warmup_ratio", 0.05),
        per_device_train_batch_size=cfg.get("per_device_train_batch_size", 8),
        per_device_eval_batch_size=4,
        gradient_accumulation_steps=cfg.get("gradient_accumulation_steps", 4),
        bf16=cfg.get("bf16", True),
        logging_steps=10,
        eval_strategy="steps" if eval_path else "no",
        eval_steps=cfg.get("eval_steps", 50),
        save_steps=cfg.get("save_steps", 50),
        save_total_limit=2,
        report_to=[],
        seed=cfg.get("seed", 42),
    )
    trainer = Trainer(
        model=model,
        args=training_args,
        train_dataset=tokenized["train"],
        eval_dataset=tokenized["validation"] if eval_path else None,
        data_collator=collator,
    )
    trainer.train()
    trainer.save_model(out_dir)
    tokenizer.save_pretrained(out_dir)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
