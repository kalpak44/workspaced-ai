package io.github.kalpak44.workspacedai.vmmanager.cloudflare;

/** A 404: only a delete treats it as success, everywhere else it is a failure like any other. */
final class HttpCloudflareDnsGone extends CloudflareException {

  HttpCloudflareDnsGone(String request) {
    super("Cloudflare answered 404 on " + request);
  }
}
