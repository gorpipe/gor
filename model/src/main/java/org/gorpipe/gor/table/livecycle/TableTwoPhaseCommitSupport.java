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
        deleteTempMainFileMeta();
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
            if (this.table.getLinkPath() != null ||  TableInfoBase.USE_LINKS) {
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

                // Appending to the link file is what makes the new version visible, so it must stay last.
                LinkFile.load((StreamSource) table.fileReader.resolveDataSource(
                        table.fileReader.createSourceReference(table.getLinkPath(), true)))
                    .appendEntry(table.getPath(), "")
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
        table.incrementSerial();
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

    /**
     * Not named as the temp main file's meta (x.temp.gord.meta): the file reader moves a file's meta along with it,
     * before the file itself, so the move of the main file would publish the meta first (see commit()).
     */
    protected String getTempMetaFileName() {
        return getTempFileName(table.getMetaPath());
    }

    /**
     * Delete the temp main file's own meta (x.temp.gorz.meta): the move of the temp main file would carry it onto the
     * meta file before this commit's meta (see commit()).  It is the meta of the written content when the content was
     * moved in with its meta (file tables), or one left by an interrupted commit of an older version.
     */
    private void deleteTempMainFileMeta() {
        String tempMainMeta = getTempMainFileName() + DataType.META.suffix;
        try {
            if (table.fileReader.exists(tempMainMeta)) {
                table.fileReader.delete(tempMainMeta);
            }
        } catch (IOException e) {
            throw new GorSystemException("Could not delete temp meta file " + tempMainMeta, e);
        }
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
