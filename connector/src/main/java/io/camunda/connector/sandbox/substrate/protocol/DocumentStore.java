package io.camunda.connector.sandbox.substrate.protocol;

/** Where input documents come from and output documents go. The reference type belongs to the implementation. */
public interface DocumentStore {

  /**
   * Reads at most {@code limit} bytes of a document. A document longer than {@code limit} returns exactly
   * {@code limit} bytes, so a caller passing one byte more than it accepts detects an oversized document without
   * reading all of it.
   */
  byte[] readAtMost(Object reference, int limit);

  /** Stores the content of an output file and returns its document reference. */
  Object create(String path, byte[] content);
}
