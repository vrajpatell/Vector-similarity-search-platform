package io.vse.storage;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vse.engine.Document;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Compact binary encoding of a {@link Document}. Vectors are written as raw IEEE-754 floats (a
 * JSON float array is ~3x larger and slow to parse); metadata stays JSON for flexibility.
 *
 * <pre>
 *   utf    id
 *   int    dims (-1 = no vector)   float[dims]
 *   int    textLen (-1 = no text)  byte[textLen] UTF-8
 *   int    fieldsLen               byte[fieldsLen] JSON object
 * </pre>
 */
public final class DocumentCodec {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

  private DocumentCodec() {}

  public static byte[] encode(Document d) {
    try {
      ByteArrayOutputStream bytes = new ByteArrayOutputStream(
          64 + (d.vector() == null ? 0 : d.vector().length * 4));
      DataOutputStream out = new DataOutputStream(bytes);
      write(d, out);
      out.flush();
      return bytes.toByteArray();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public static void write(Document d, DataOutputStream out) throws IOException {
    out.writeUTF(d.id());
    float[] v = d.vector();
    if (v == null) {
      out.writeInt(-1);
    } else {
      out.writeInt(v.length);
      for (float f : v) {
        out.writeFloat(f);
      }
    }
    if (d.text() == null) {
      out.writeInt(-1);
    } else {
      byte[] t = d.text().getBytes(StandardCharsets.UTF_8);
      out.writeInt(t.length);
      out.write(t);
    }
    byte[] fields = JSON.writeValueAsBytes(d.fields());
    out.writeInt(fields.length);
    out.write(fields);
  }

  public static Document decode(byte[] data) {
    try {
      return read(new DataInputStream(new ByteArrayInputStream(data)));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public static Document read(DataInputStream in) throws IOException {
    String id = in.readUTF();
    int dims = in.readInt();
    float[] vector = null;
    if (dims >= 0) {
      vector = new float[dims];
      for (int i = 0; i < dims; i++) {
        vector[i] = in.readFloat();
      }
    }
    int textLen = in.readInt();
    String text = null;
    if (textLen >= 0) {
      text = new String(in.readNBytes(textLen), StandardCharsets.UTF_8);
    }
    int fieldsLen = in.readInt();
    Map<String, Object> fields = JSON.readValue(in.readNBytes(fieldsLen), MAP);
    return new Document(id, vector, text, fields);
  }
}
