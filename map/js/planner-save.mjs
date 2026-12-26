// Saves shortly after each change, one request at a time. A failed save keeps
// the plan marked as unsaved and is retried; the page is told every state.
const RETRY_DELAYS = [2_000, 5_000, 15_000, 30_000];

export class Autosaver {
  // send() posts the current plan. onChange({ state, error }) reports
  // 'saved', 'waiting', 'saving', 'failed' or 'expired'.
  constructor({ send, onChange, onAnswer, delay = 800 }) {
    Object.assign(this, { send, onChange, onAnswer, delay });
    this.version = this.savedVersion = this.failures = 0;
    this.state = 'saved';
  }

  get unsaved() { return this.version !== this.savedVersion; }

  report(state, error = null) {
    this.state = state;
    this.onChange({ state, error });
  }

  changed() {
    this.version++;
    if (this.state === 'expired') return;
    if (!this.running) this.report('waiting');
    this.schedule(this.delay);
  }

  schedule(delay) {
    clearTimeout(this.timer);
    this.timer = setTimeout(() => this.flush(), delay);
  }

  // Resolves to whether the newest version is on the server.
  async flush() {
    clearTimeout(this.timer);
    while (this.running) await this.running;
    if (!this.unsaved) return true;
    if (this.state === 'expired') return false;
    this.running = this.save();
    const saved = await this.running;
    return saved && !this.unsaved;
  }

  async save() {
    const version = this.version;
    this.report('saving');
    try {
      const answer = await this.send();
      this.running = null;
      this.savedVersion = version;
      this.failures = 0;
      // An answer about an older version must not judge what is on screen now.
      if (this.unsaved) { this.report('waiting'); this.schedule(this.delay); }
      else { this.onAnswer(answer); this.report('saved'); }
      return true;
    } catch (error) {
      this.running = null;
      if (error.status === 410) { this.report('expired', error); return false; }
      this.report('failed', error);
      // The server refused this plan, so sending it again changes nothing.
      const refused = error.status >= 400 && error.status < 500 && ![408, 425, 429].includes(error.status);
      if (!refused) this.schedule(RETRY_DELAYS[Math.min(this.failures++, RETRY_DELAYS.length - 1)]);
      else if (this.version !== version) this.schedule(this.delay);
      return false;
    }
  }
}
