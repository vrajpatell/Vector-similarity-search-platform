package io.vse.engine;

/** One operation of a bulk request. */
public sealed interface BulkOp {

  String id();

  record Index(Document doc) implements BulkOp {
    @Override
    public String id() {
      return doc.id();
    }
  }

  record Delete(String id) implements BulkOp {}
}
