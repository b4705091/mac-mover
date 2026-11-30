package dev.macmover.relay;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** PhoneFiles' store over a plain folder: the desktop relay's stand-in for the phone's Downloads. */
public final class FolderStore implements PhoneFiles.FileStore {
  private final File dir;

  public FolderStore(File dir) throws IOException {
    this.dir = dir;
    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
  }

  @Override public List<PhoneFiles.Entry> list() {
    List<PhoneFiles.Entry> out = new ArrayList<>();
    File[] files = dir.listFiles();
    if (files == null) return out;
    for (File f : files) {
      if (f.isFile() && !f.getName().startsWith(".")) out.add(new PhoneFiles.Entry(f.getName(), f.length(), f.lastModified()));
    }
    out.sort((a, b) -> a.name.compareTo(b.name));
    return out;
  }

  @Override public PhoneFiles.Upload create(String name) throws IOException {
    String safe = PhoneFiles.safeName(name);
    File part = new File(dir, ".partial-" + UUID.randomUUID());
    OutputStream os = new FileOutputStream(part);
    return new PhoneFiles.Upload() {
      @Override public OutputStream out() { return os; }
      @Override public String commit() throws IOException {
        File target = free(safe);
        Files.move(part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
        return target.getName();
      }
      @Override public void abort() { part.delete(); }
    };
  }

  /** "a.txt", then "a (1).txt", "a (2).txt"..., as Android's Downloads names duplicates. */
  private File free(String name) {
    File f = new File(dir, name);
    int dot = name.lastIndexOf('.');
    String stem = dot > 0 ? name.substring(0, dot) : name;
    String ext = dot > 0 ? name.substring(dot) : "";
    for (int i = 1; f.exists(); i++) f = new File(dir, stem + " (" + i + ")" + ext);
    return f;
  }

  @Override public InputStream open(String name) throws IOException {
    File f = new File(dir, PhoneFiles.safeName(name));
    return f.isFile() ? new FileInputStream(f) : null;
  }
}
