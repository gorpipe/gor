package org.gorpipe.gor.table.livecycle;

import org.gorpipe.exceptions.GorSystemException;
import org.gorpipe.gor.driver.linkfile.LinkFile;
import org.gorpipe.gor.driver.meta.DataType;
import org.gorpipe.gor.driver.providers.stream.sources.StreamSource;
import org.gorpipe.gor.table.TableHeader;
import org.gorpipe.gor.table.util.PathUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;


/**
 * Helper class to implement table live cycle with two phase commit.
 *
 */
public abstract class TableTwoPhaseCommitSupport extends TableLifeCycleSupport implements TableTwoPhaseCommit {

    private static final Logger log = LoggerFactory.getLogger(TableTwoPhaseCommitSupport.class);

    private int linkSerial;  // Serial for the link entry, set (and range checked) in commitRequest.

    /**
     * Main constructor.
     *
     * @param table              table to support.
     */
    protected TableTwoPhaseCommitSupport(TableInfoBase table) {
        super(table);
    }

    @Override
    public void commitRequest() {
        initialize();
        updateMetaBeforeSave();
        saveTempMainFile();
        if (!table.isUseEmbeddedHeader()) {
            saveTempMetaFile();
        }
    }

    @Override
    public void commit() {
        // Publish the main file (the lines) before the meta file (the header with the serial).  Readers don't lock, so
        // a reader in between sees the old serial with the new lines, never a new serial with old lines (a reader that
        // sees serial N always sees content >= N).  Otherwise readers that only reload on serial change can keep
        // stale lines until the next commit.
        try {
            if (isLinkTable()) {
                // Already under the table folder (resolving it against the folder again doubled a relative folder).
                var newVersionPath = table.getNewVersionedFileName();

                updateFromTempFile(getTempMainFileName(), newVersionPath);
                if (!table.isUseEmbeddedHeader()) {
                    updateFromTempFile(getTempMetaFileName(),
                            newVersionPath + DataType.META.suffix);
                }
                if (!PathUtils.isAbsolutePath(newVersionPath)) {
                    // Project relative (relative table path).  Link entries that are relative are read relative to the
                    // link file, so store the project form, as a reader loading the table gets it from the link.
                    try (var newVersionSource = table.fileReader.resolveUrl(newVersionPath)) {
                        newVersionPath = newVersionSource.getProjectLinkFileContent();
                    }
                }
                this.table.setPath(newVersionPath);

                // Appending to the link file is what makes the new version visible, so it must stay last.  The entry
                // gets the table serial, so the table and the link agree.
                loadLink()
                    .appendEntry(table.getPath(), "", null, linkSerial, table.fileReader)
                    .save(table.fileReader);

            } else {
                updateFromTempFile(getTempMainFileName(), table.getPath());
                if (!table.isUseEmbeddedHeader()) {
                    updateFromTempFile(getTempMetaFileName(), table.getMetaPath());
                }
            }

        } catch (IOException e) {
            throw new GorSystemException("Could not commit " + table.getPath(), e);
        } finally {
            // Also after a partial failure: an id computed since commitRequest (new serial) may not match the files.
            table.resetIdAfterCommit();
        }

        if (table.isUseHistory()) {
            tableLog.commit(table.getFileReader());
        }
    }

    /**
     * Update the dictionary file from this.
     */
    @Override
    public void save() {
        commitRequest();
        commit();
        explicitlySetHeaderProbs.clear();
    }

    protected void updateMetaBeforeSave() {
        // A link table takes the link's next serial too: the link's serials only grow, so every version gets a serial
        // no other version had, even after a rollback removed the latest version (readers clear their entries on a
        // serial change, see DictionaryTableReader.reload).
        table.incrementSerial(table.getLinkPath() != null ? loadLink().getNextSerial() : 0);
        if (isLinkTable()) {
            // Link serials are int: check here, before any file is moved, not half way through commit.
            String serial = table.header.getProperty(TableHeader.HEADER_SERIAL_KEY);
            try {
                linkSerial = Math.toIntExact(Long.parseLong(serial));
            } catch (ArithmeticException e) {
                throw new GorSystemException("Table serial " + serial + " too large for link file " + table.getLinkPath(), e);
            }
        }
    }

    private boolean isLinkTable() {
        return this.table.getLinkPath() != null || TableInfoBase.USE_LINKS;
    }

    private LinkFile loadLink() {
        try {
            return LinkFile.load((StreamSource) table.fileReader.resolveDataSource(
                    table.fileReader.createSourceReference(table.getLinkPath(), true)));
        } catch (IOException e) {
            throw new GorSystemException("Could not load link file " + table.getLinkPath(), e);
        }
    }

    protected void saveTempMetaFile() {
        try(OutputStream os = table.fileReader.getOutputStream(getTempMetaFileName()))  {
            os.write(table.header.formatHeader().getBytes(StandardCharsets.UTF_8));
        } catch (IOException ioe) {
            throw new GorSystemException("Could not save meta file", ioe);
        }
    }

    protected abstract void saveTempMainFile();

    protected String getTempMainFileName() {
        return getTempFileName(table.getPath());
    }

    protected String getTempMetaFileName() {
        return getTempMainFileName() + DataType.META.suffix;
    }

    protected String getTempFileName(String pathString) {
        pathString = insertTempIntoFileName(pathString);
        pathString = insertTableFolderIntoFilePath(pathString);
        return pathString;
    }

    private String insertTableFolderIntoFilePath(String pathString) {
        String fileName = PathUtils.getFileName(pathString);
        return PathUtils.resolve(table.getFolderPath(), fileName);
    }

    private String insertTempIntoFileName(String pathString) {
        int lastDotIndex = pathString.lastIndexOf('.');
        if (lastDotIndex < 0) {
            return pathString + ".temp";
        } else {
            return pathString.substring(0, lastDotIndex ) + ".temp" + pathString.substring(lastDotIndex);
        }
    }

    protected void updateFromTempFile(String tempFile, String file) throws IOException {
        log.debug("Updating main file ({}) from {}", file, tempFile);
        if (table.fileReader.exists(tempFile)) {
            table.fileReader.move(tempFile, file);
        }
    }
}
