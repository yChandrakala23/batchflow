"""Records how many tokens a real local model uses to answer four kinds of prompts. Needs Ollama with llama3.1.

Writes data/reply_lengths.jsonl. Safe to stop and restart: prompts already answered are skipped.
"""
import json, pathlib, urllib.request

OUT = pathlib.Path(__file__).resolve().parent.parent / "data" / "reply_lengths.jsonl"
MAX_OUTPUT = 512
REVIEWS = [
    "The headphones sound great but the left side stopped working after two weeks.",
    "Delivery was a day early and the lamp looks exactly like the photo.",
    "It's a kettle. It boils water. Nothing more to say.",
    "The support team in Leeds replaced my broken blender within three days, no questions asked.",
    "I ordered a large on 4 March and received a small. Still waiting for a reply.",
    "Battery lasts about nine hours, less than the twelve they advertise, but the screen is lovely.",
    "My daughter Mia adores this puzzle. We finished it in one afternoon.",
    "The app crashes every time I open the settings page on my tablet.",
    "Decent chair for 80 euros, although assembly took me two hours.",
    "Worst purchase this year. The zip broke on the first day of our trip to Rome.",
    "Works as described. The manual is only in German, which was a small surprise.",
    "I bought three of these for the office and all of them still work after a year.",
]
TOPICS = ["how a rainbow forms", "what inflation is", "how vaccines work", "why the sky is blue", "what an API is",
          "how tides work", "what photosynthesis does", "how a bicycle stays upright", "what a black hole is",
          "how bread rises", "what encryption does", "why leaves change colour in autumn"]
TASKS = {
    "classify": [f"Classify this review as positive, negative or neutral. Reply with one word.\n\n{r}" for r in REVIEWS],
    "extract": [f"Extract the product, the problem (or null) and any place, date or number as compact JSON. Reply with "
                f"JSON only.\n\n{r}" for r in REVIEWS],
    "reply": [f"Write a polite two-sentence reply to this customer review.\n\n{r}" for r in REVIEWS],
    "explain": [f"Explain {t} in one paragraph for a curious adult." for t in TOPICS],
}


def ask(prompt):
    body = {"model": "llama3.1", "prompt": prompt, "stream": False,
            "options": {"num_predict": MAX_OUTPUT, "num_ctx": 1024, "num_thread": 4, "seed": 1}}
    request = urllib.request.Request("http://127.0.0.1:11434/api/generate", json.dumps(body).encode())
    return json.load(urllib.request.urlopen(request, timeout=300))


def main():
    done = {json.loads(line)["prompt"] for line in OUT.read_text("utf-8").splitlines()} if OUT.exists() else set()
    with OUT.open("a", encoding="utf-8", newline="\n") as out:
        for i in range(12):  # one of each kind per round, so a partial file is still balanced
            for task, prompts in TASKS.items():
                if prompts[i] in done:
                    continue
                reply = ask(prompts[i])
                out.write(json.dumps({"task": task, "prompt": prompts[i], "input_tokens": reply["prompt_eval_count"],
                                      "output_tokens": reply["eval_count"], "stopped": reply["done_reason"]}) + "\n")
                out.flush()


if __name__ == "__main__":
    main()
