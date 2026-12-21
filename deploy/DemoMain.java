package io.vse.server;

import io.vse.engine.SearchEngine;
import io.vse.server.security.Security;

/**
 * Private, disposable Java worker behind the Vercel adapter ({@code api/index.mjs}). It listens
 * on a random loopback port that only the adapter can reach.
 */
public final class DemoMain {
  public static void main(String[] args) throws Exception {
    var engine = SearchEngine.inMemory();
    for (String type : new String[] {"hnsw", "ivf", "flat"}) {
      String name = type.equals("hnsw") ? "demo-products" : "demo-" + type;
      DemoData.load(engine, name, 1500, 64, type, false);
    }
    // Defense in depth: the adapter forwards only read, search, benchmark and explorer routes;
    // the engine itself also refuses writes and administration and applies the demo limits.
    var api = new HttpApi(engine, "127.0.0.1", 0, Security.readOnly(), Limits.demo());
    // The adapter passes the visitor's address, so rate limits apply per visitor rather than to
    // every visitor of this instance at once. Nothing else can reach the port to spoof it.
    api.trustForwardedFor(true);
    api.start();
    System.out.println("READY " + api.port());
    // A worker must never outlive its parent function process.
    while (System.in.read() != -1) {}
    api.close();
    engine.close();
  }
}
