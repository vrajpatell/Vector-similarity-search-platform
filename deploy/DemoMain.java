package io.vse.server;

import io.vse.engine.SearchEngine;

/** Private, disposable Java worker. Only the Vercel adapter is publicly reachable. */
public final class DemoMain {
  public static void main(String[] args) throws Exception {
    var engine = SearchEngine.inMemory();
    for (String type : new String[] {"hnsw", "ivf", "flat"}) {
      String name = type.equals("hnsw") ? "demo-products" : "demo-" + type;
      DemoData.load(engine, name, 1500, 64, type);
    }
    var api = new HttpApi(engine, "127.0.0.1", 0);
    api.start();
    System.out.println("READY " + api.port());
    // A worker must never outlive its parent function process.
    while (System.in.read() != -1) {}
    api.close();
    engine.close();
  }
}
