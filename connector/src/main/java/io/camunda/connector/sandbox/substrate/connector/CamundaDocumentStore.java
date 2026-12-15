package io.camunda.connector.sandbox.substrate.connector;

import io.camunda.connector.api.document.Document;
import io.camunda.connector.api.document.DocumentCreationRequest;
import io.camunda.connector.api.document.DocumentFactory;
import io.camunda.connector.sandbox.substrate.protocol.DocumentStore;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URLConnection;
import java.util.Objects;

/** {@link DocumentStore} over Camunda documents: inputs are {@link Document}s, outputs become new documents. */
final class CamundaDocumentStore implements DocumentStore {

  private final DocumentFactory documents;
  private final long processInstanceKey;

  CamundaDocumentStore(DocumentFactory documents, long processInstanceKey) {
    this.documents = Objects.requireNonNull(documents);
    this.processInstanceKey = processInstanceKey;
  }

  @Override
  public byte[] readAtMost(Object reference, int limit) {
    if (!(reference instanceof Document document)) {
      throw new IllegalArgumentException("an input document is not a Camunda document reference");
    }
    try (InputStream in = document.asInputStream()) {
      return in.readNBytes(limit);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read an input document", e);
    }
  }

  @Override
  public Object create(String path, byte[] content) {
    String fileName = path.substring(path.lastIndexOf('/') + 1);
    String contentType = URLConnection.guessContentTypeFromName(fileName);
    return documents.create(DocumentCreationRequest.from(content)
        .fileName(fileName)
        .contentType(contentType == null ? "application/octet-stream" : contentType)
        .processInstanceKey(processInstanceKey)
        .build());
  }
}
