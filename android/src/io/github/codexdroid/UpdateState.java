package io.github.codexdroid;

/** Owned by the application. An Activity can observe an operation but cannot own its lifetime. */
final class UpdateState {
  enum Phase {
    IDLE,
    DOWNLOADING,
    VERIFYING,
    READY,
    ERROR
  }

  Phase phase = Phase.IDLE;
  int operation;
  boolean github;
  private int auth;

  boolean busy() {
    return phase == Phase.DOWNLOADING || phase == Phase.VERIFYING;
  }

  int begin(boolean independent, int generation, boolean cached) {
    github = independent;
    auth = generation;
    phase = cached ? Phase.VERIFYING : Phase.DOWNLOADING;
    return ++operation;
  }

  boolean accepts(int id, int generation) {
    return operation == id && busy() && (github || auth == generation);
  }

  boolean verify(int id, int generation) {
    if (!accepts(id, generation)) return false;
    phase = Phase.VERIFYING;
    return true;
  }

  boolean finish(int id, int generation, boolean success) {
    if (!accepts(id, generation)) return false;
    phase = success ? Phase.READY : Phase.ERROR;
    return true;
  }

  void authChanged(int generation) {
    if (!github && auth != generation) clear();
  }

  void clear() {
    ++operation;
    phase = Phase.IDLE;
  }
}
