package io.github.kalpak44.workspacedai.agenthub.tunnel;

import java.util.ArrayDeque;
import java.util.Deque;

final class WorkerRegistryPool {

  final Deque<Worker> idle = new ArrayDeque<>();

  int open;
}
