package io.camunda.connector.sandbox.substrate.protocol;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/** In-memory {@link DocumentStore}. References are strings like {@code doc-1}. */
final class FakeDocumentStore implements DocumentStore {

  final Map<String, byte[]> documents = new HashMap<>();
  int reads;
  private int created;

  String add(byte[] content) {
    String reference = "doc-" + (++created);
    documents.put(reference, content);
    return reference;
  }

  @Override
  public byte[] readAtMost(Object reference, int limit) {
    reads++;
    byte[] content = documents.get((String) reference);
    if (content == null) {
      throw new IllegalStateException("unknown document " + reference);
    }
    return Arrays.copyOf(content, Math.min(limit, content.length));
  }

  @Override
  public Object create(String path, byte[] content) {
    return add(content);
  }

  byte[] content(Object reference) {
    return documents.get((String) reference);
  }
}
