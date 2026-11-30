package io.github.kalpak44.workspacedai.vmmanager.hetzner;

/** A 404: only a delete treats it as success, everywhere else it is a failure like any other. */
final class HttpHetznerClientGone extends HetznerException {

  HttpHetznerClientGone(String request) {
    super("Hetzner answered 404 on " + request);
  }
}
