package org.gorpipe.gor.table.livecycle;

import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.gorpipe.exceptions.GorDataException;
import org.gorpipe.exceptions.GorException;
import org.gorpipe.exceptions.GorResourceException;
import org.gorpipe.gor.driver.DataSource;
import org.gorpipe.gor.driver.linkfile.LinkFile;
import org.gorpipe.gor.driver.providers.stream.sources.StreamSource;
import org.gorpipe.gor.driver.meta.DataType;
import org.gorpipe.gor.model.FileReader;
import org.gorpipe.gor.model.GorOptions;
import org.gorpipe.gor.session.ProjectContext;
import org.gorpipe.gor.table.TableHeader;
import org.gorpipe.gor.table.TableInfo;
import org.gorpipe.gor.table.util.PathUtils;
import org.gorpipe.gor.util.DataUtil;
import org.gorpipe.gor.util.Util;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Objects;
import java.util.stream.Stream;

import static org.gorpipe.gor.table.util.PathUtils.*;

/**
 * Abstract class representing table (table info part).
 * Covers:
 * - basic table info (name, path, etc).
 * - table metadata, including basic metadata loading.
 * <p>
 * Does not cover:
 * - building blocks/mechanism for updating table (including support for transactions and two phase commit).
 * - Loading of data/entries
 */
public abstract class TableInfoBase implements TableInfo {

    private static final Logger log = LoggerFactory.getLogger(TableInfoBase.class);

    public static boolean USE_LINKS = Boolean.parseBoolean(System.getProperty("gor.table.use.links", "false"));

    protected static final boolean FORCE_SAME_COLUMN_NAMES = Boolean.parseBoolean(System.getProperty("gor.table.validate.columnNames", "true"));
    public static final String HISTORY_DIR_NAME = "history";

    private volatile String path;       // Path to the tables gord file (currently absolute instead of real for compatibility with older code).  volatile: a link table moves to its newest version (see reloadLatest).
    private final String folderPath;    // Path to the table folder.  The table folder is hidden folder that sits next to the
                                        // table and contains various files related to it.
    private final String linkPath;      // Path to the link file.
    private final String rootUri;       // uri to table root (just to improve performance when working with uri's).
    private String name;          // Name of the table.
    protected volatile String id = null;         // Unique id (based on full path (and possibly timestamp), just so we don't always have to refer to full path).  volatile: lazily computed in getId().
    private final Object idLock = new Object();  // Guards path+id moves and the header (re)load, so an id is never published for a path or serial it was not computed from.
    private long idGeneration = 0;               // Bumped (under idLock) whenever path moves or id is reset; an id computed for an older generation is not published.

    protected TableHeader header; // Header info.

    protected final FileReader fileReader;

    protected boolean useEmbeddedHeader = false;  // Should the header be embedded in the table file stored in header file the table data dir.


    /**
     * Main constructor.
     *
     * @param uri              path to the dictionary file or folder.
     */
    protected TableInfoBase(String uri, FileReader inputFileReader, TableHeader header) {
        this.header = header;
        var secureFileReader = inputFileReader != null ? inputFileReader : ProjectContext.DEFAULT_READER;
        DataSource source = secureFileReader.resolveUrl(uri);

        this.fileReader = secureFileReader;
        var realUri = source.getTopSourceReference().getUrl();

        var fileName = PathUtils.getFileName(source.getFullPath());
        this.name = FilenameUtils.removeExtension(fileName);

        if (safeCheckExists(PathUtils.resolve(realUri, DataUtil.toFile(GorOptions.DEFAULT_FOLDER_DICTIONARY_NAME, DataType.GORD_INTERNAL_LINK)))) {
            // Not all data sources support isDirectory (so just check for the dict file)
            // GORDFOLDER VERSIONED:  with folder (containing versioned link file) passed in.
            this.rootUri = realUri;
            this.folderPath = rootUri;
            this.linkPath = PathUtils.resolve(rootUri, DataUtil.toFile(GorOptions.DEFAULT_FOLDER_DICTIONARY_NAME, DataType.GORD_INTERNAL_LINK));
            try (var linkFileSource = resolveGordUrl(linkPath)) {
                // Can not use getFullPath as for s3data that gives actual s3 url (which we might not have creds for).
                this.path = linkFileSource != null ? linkFileSource.getProjectLinkFileContent() : getNewVersionedFileName();
            }
        } else if (safeCheckExists(PathUtils.resolve(realUri, GorOptions.DEFAULT_FOLDER_DICTIONARY_NAME))) {
            // Not all data sources support isDirectory (so just check for the dict file)
            // GORDFOLDER:  with std thedict passed in (gord folder).
            this.rootUri = realUri;
            this.folderPath = rootUri;
            this.path = PathUtils.resolve(rootUri, GorOptions.DEFAULT_FOLDER_DICTIONARY_NAME);
            this.linkPath = null;
        } else if (safeCheckExists(realUri) || (!PathUtils.isMarkedAsFolder(realUri) && !USE_LINKS)) {
            // STD GORD:  Existing old school dict file OR new dict (not folder and not with USE_LINKS=true).
            this.rootUri = normalize(PathUtils.getParent(realUri));
            this.folderPath = PathUtils.resolve(rootUri, "." + this.name);
            this.linkPath = null;
            this.path = PathUtils.resolve(rootUri, fileName);
        } else {
            // GORDFOLDER VERSIONED: New dict with USE_LINKS=true (versioned).
            this.rootUri = realUri;
            this.folderPath = rootUri;
            this.linkPath = PathUtils.resolve(rootUri, DataUtil.toFile(GorOptions.DEFAULT_FOLDER_DICTIONARY_NAME, DataType.GORD_INTERNAL_LINK));
            this.path = getNewVersionedFileName();
        }
    }

    @Override
    public String getName() {
        return this.name;
    }

    @Override
    public String getPath() {
        return this.path;
    }

    protected void setPath(String path) {
        synchronized (idLock) {
            if (!Objects.equals(path, this.path)) {
                this.path = path;
                resetId();  // The id is based on the path.
            }
        }
    }

    /**
     * Commit support: bump the serial.  Under idLock, as getId reads the serial under it.
     */
    void incrementSerial() {
        synchronized (idLock) {
            String oldSerial = this.header.getProperty(TableHeader.HEADER_SERIAL_KEY);
            this.header.setProperty(TableHeader.HEADER_SERIAL_KEY,
                    oldSerial != null ? String.valueOf(Long.parseLong(oldSerial) + 1) : "1");
            resetId();
        }
    }

    /**
     * Commit support: the commit changed the table content and serial, both part of the id, so compute it again (a
     * link table also moves path, see {@link #setPath}; a non-link table keeps it).
     */
    void resetIdAfterCommit() {
        synchronized (idLock) {
            resetId();
        }
    }

    /** Must hold idLock. */
    private void resetId() {
        this.id = null;
        this.idGeneration++;
    }

    @Override
    public String getRootPath() {
        return rootUri;
    }

    @Override
    public String getFolderPath() {
        return folderPath;
    }

    public String getLinkPath() {
        return linkPath;
    }

    /**
     * Folder that relative entry paths are resolved against when reading: the folder of the dictionary file.  For a
     * versioned table folder ({@code thedict.gord.link}) that is the folder of the linked dictionary file, which may
     * be below the table folder (ENGKNOW-4199).  Otherwise the same as {@link #getRootPath()}.
     */
    public String getContentRootPath() {
        return linkPath != null ? PathUtils.getParent(PathUtils.resolve(rootUri, path)) : rootUri;
    }

    @Override
    public String[] getColumns() {
        return this.header.getColumns();
    }

    @Override
    public String getProperty(String key) {
        return this.header.getProperty(key);
    }

    @Override
    public boolean containsProperty(String key) {
        return this.header.containsProperty(key);
    }

    @Override
    public String formatHeader() {
        return header.formatHeader();
    }

    public String getSecurityContext() {
        return fileReader != null ? fileReader.getSecurityContext() : "";
    }

    public boolean isUseEmbeddedHeader() {
        return useEmbeddedHeader;
    }

    /**
     * Get ID for the table, based on path and timestamp.
     * @return ID for the table.
     */
    public String getId() {
        while (true) {
            String current = this.id;
            if (current != null) {
                return current;
            }
            // Lazy initialization.  Take path and serial together under idLock (a reload loads the header under it
            // too, so the serial is never read half loaded), get the source metadata (remote) outside it, and publish
            // only if the path has not moved meanwhile; else compute again for the new path.
            String snapshotPath;
            String serial;
            long generation;
            synchronized (idLock) {
                if (this.id != null) {
                    return this.id;
                }
                if (this.header.getProperty(TableHeader.HEADER_SERIAL_KEY) == null) {
                    loadMeta();
                }
                snapshotPath = this.path;
                serial = this.header.getProperty(TableHeader.HEADER_SERIAL_KEY);
                serial = serial != null ? serial : "";
                generation = this.idGeneration;
            }
            String computed;
            try {
                computed = this.fileReader.resolveUrl(snapshotPath).getSourceMetadata().getUniqueId() + serial;
            } catch (GorResourceException e) {
                // Assuming we could not access the source meta.
                computed = Util.md5(snapshotPath) + serial;
            }
            synchronized (idLock) {
                if (generation == this.idGeneration) {
                    if (this.id == null) {
                        this.id = computed;
                    }
                    return this.id;
                }
            }
        }
    }

    public String getProjectPath() {
        return fileReader != null && fileReader.getCommonRoot() != null ? fileReader.getCommonRoot() : PathUtils.getCurrentAbsolutePath();
    }

    protected String getContentReal(String relativePath) {
        return resolve(getRootPath(), relativePath);
    }

    public boolean isValidateFiles() {
        return Boolean.parseBoolean(getConfigTableProperty(TableHeader.HEADER_VALIDATE_FILES_KEY,
                System.getProperty("GOR_TABLE_VALIDATE_FILES", "true")));
    }

    public boolean isUseHistory() {
        return Boolean.parseBoolean(getConfigTableProperty(TableHeader.HEADER_USE_HISTORY_KEY, "true"));
    }

    public FileReader getFileReader() {
        return fileReader;
    }


    /**
     * Reload from file.
     * Note:  Reload is called when we open read transaction.  A link (versioned) table stays on the version it has,
     * see {@link #reloadLatest()}.
     */
    public void reload() {
        log.debug("Loading table {}", getName());
        synchronized (idLock) {
            String prevSerial = this.header.getProperty(TableHeader.HEADER_SERIAL_KEY);
            loadMeta();
            if (!Objects.equals(prevSerial, this.header.getProperty(TableHeader.HEADER_SERIAL_KEY))) {
                resetId();  // The id is based on the serial too (another process may have committed).
            }
        }
    }

    /**
     * Reload from file, and for a link (versioned) table first move to the newest version in the link file.  For
     * writers, under the table write lock (TableTransaction does this): another writer may have committed a new version
     * since this object was loaded, and saving over the loaded one would drop that commit.  Fails if the link can not
     * be read, rather than staying on (and saving over) an old version.
     */
    public void reloadLatest() {
        moveToLatestLinkVersion();
        reload();
    }

    private void moveToLatestLinkVersion() {
        if (linkPath == null) {
            return;
        }
        // Errors propagate (not fileReader.exists, which reports them as "does not exist"): if the link can not be
        // read, fail rather than stay on, and save over, an old version.
        // The link file itself (resolveDataSource does not follow links), through the reader's source reference so
        // the project root, security context and url conversion apply as for any other read.
        try (var linkSource = fileReader.resolveDataSource(fileReader.createSourceReference(linkPath, false))) {
            if (linkSource == null) {
                throw new GorResourceException("No source found for link file " + linkPath, linkPath);
            }
            if (!linkSource.exists()) {
                // A new link table that has not been saved yet.
                return;
            }
            // Simple (V0) link files are cached, and the cache does not see a rewrite by another process (other
            // node, gormanager CLI).  Drop the cached content so the link is read again.
            if (linkSource instanceof StreamSource streamSource) {
                LinkFile.invalidateCachedContent(streamSource);
            }
        } catch (IOException e) {
            throw new GorResourceException("Could not read link file " + linkPath, linkPath, e);
        }
        String latest;
        try (var linkFileSource = resolveGordUrl(linkPath)) {
            if (linkFileSource == null) {
                throw new GorResourceException("Could not resolve link file " + linkPath, linkPath);
            }
            latest = linkFileSource.getProjectLinkFileContent();
        }
        synchronized (idLock) {
            if (latest != null && !isSamePath(latest, this.path)) {
                log.debug("Link table {} moved from {} to {}", getName(), this.path, latest);
                this.path = latest;
                // Serial unknown until reload reads the new version: readers then drop what they loaded for the old
                // one (as reloadForce), even if both versions have the same serial (a link rollback followed by a
                // commit from the version before can reuse the rolled back version's serial).
                this.header.setProperty(TableHeader.HEADER_SERIAL_KEY, TableHeader.NO_SERIAL);
                resetId();  // The id is based on the version path.
            }
        }
    }

    /**
     * The link gives the version as the source resolves it, while after a commit path is formed from the folder path
     * (can be project relative): compare them resolved against the project, so the same file is not taken as a move
     * (which would reset the id on every transaction).
     */
    private boolean isSamePath(String a, String b) {
        if (a.equals(b)) {
            return true;
        }
        String projectPath = getProjectPath();
        return PathUtils.normalize(PathUtils.resolve(projectPath, a)).equals(PathUtils.normalize(PathUtils.resolve(projectPath, b)));
    }

    public String getMetaPath() {
        return DataUtil.toFile(getPath(), DataType.META);
    }

    /**
     * Get a property that could be either defined in config or in the table itself. The table has preference.
         *
     * @param key the property key.
     * @param def the value to use if the key is not found.
     * @return the value of
     */
    public String getConfigTableProperty(String key, String def) {
        if (header.containsProperty(key)) {
            return header.getProperty(key);
        } else {
            String env = System.getenv("GOR_TABLE_" + key);
            return env != null ? env : def;
        }
    }

    public Boolean getBooleanConfigTableProperty(String key, Boolean def) {
        String configValue = getConfigTableProperty(key, null);
        return configValue != null ? Boolean.valueOf(configValue) : def;
    }

    @SuppressWarnings("squid:S00108") // Emtpy blocks on purpose (enough to force meta data update)
    public void updateNFSFolderMetadata() {
        try {
            if (isLocal(getRootPath())) {
                try (Stream<String> paths = fileReader.list(rootUri)) {
                    // Intentionally empty.
                }
                if (fileReader.exists(getFolderPath())) {
                    try (Stream<String> paths = fileReader.list(getFolderPath())) {
                        // Intentionally empty.
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Error when listing dirs (to force refresh of meta data)", e);
        }
    }

    @Override
    public void reloadMeta() {
        loadMeta();
        this.id = null;
    }

    /**
     * Parse/load the table header.
     */
    protected void loadMeta() {
        log.debug("Parsing header for {}", getName());

        this.header.clear();
        // Add props in increasing priority order.
        this.header.loadAndMergeMeta(fileReader, getPath()); // Embedded
        this.header.loadAndMergeMeta(fileReader, getMetaPath()); // External
    }


    /**
     * Validate that the content of the given file matches the content of the table.
     * @param file  file to validate
     */
    protected void validateFile(String file) {
        // Validate file existence.
        log.trace("Start validating file");
        try {
            if (!fileReader.exists(file) && PathUtils.isLocal(file)) {
                throw new GorDataException(String.format("Entry %s does not exists!", file));
            }
        } catch (GorException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new GorDataException(String.format("Entry %s can not be verified!", file), ex);
        }

        // Validate file columns.
        updateValidateHeader(file);

        log.trace("Done validating file");
    }

    public void updateValidateHeader(String file) {
        // Validate that line matches header columns.

        TableHeader lineHeader = parseHeaderFromFile(file);

        if (ArrayUtils.isEmpty(this.header.getColumns())
                || (!this.header.isProper() && lineHeader.isProper() && this.header.getColumns().length == lineHeader.getColumns().length)) {
            // Have better header.
            this.header.setColumns(lineHeader.getColumns());
        } else {
            // Validate the header.
            if (this.header.getColumns().length != lineHeader.getColumns().length) {
                throw new GorDataException(
                        String.format("Can not update dictionary %s. The number of columns does not match (dict: %d (%s), line: %d (%s))",
                            getPath(),
                            this.header.getColumns().length, String.join(",", this.header.getColumns()),
                            lineHeader.getColumns().length, String.join(",", lineHeader.getColumns())),
                        -1, lineHeader.toString(), header.toString());
            }

            if (FORCE_SAME_COLUMN_NAMES && this.header.isProper() && lineHeader.isProper() &&
                    !String.join(",", this.header.getColumns()).equals(String.join(",", lineHeader.getColumns()))) {
                throw new GorDataException(
                        String.format("Can not update dictionary %s.  The columns do not match (dict: %s vs line: %s)",
                            getPath(),
                            String.join(",", this.header.getColumns()),
                            String.join(",", lineHeader.getColumns())),
                        -1, lineHeader.toString(), header.toString() );
            }
        }
    }

    private boolean safeCheckExists(String path) {
        try {
            return fileReader.exists(path);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Collect header information from the table line (i.e. the file the line references).
     *
     * @param file the data file.
     * @return new header object inferred from the table file.
     */
    protected TableHeader parseHeaderFromFile(String file) {
        TableHeader newHeader = header.newLineHeader();

        try {
            String headerLine = fileReader.readHeaderLine(file);
            newHeader.setColumns(headerLine != null ? headerLine.split("\t") : new String[]{""});
        } catch (Exception e) {
            throw new GorDataException("Could not get header for validation from input file " + file, e);
        }

        return newHeader;
    }

    protected String getNewVersionedFileName() {
        return PathUtils.resolve(getFolderPath(),
                PathUtils.injectRandomStringIntoFileName("version" + DataType.GORD.suffix));
    }

    /**
     * Resolve gord path.  Traverses and fins thddict.gord files.
     * @param path  path to resolve.  Should be gord path.
     * @return the path to the acutal gord file.
     */
    protected DataSource resolveGordUrl(String path) {
        var source = fileReader.resolveUrl(path);
        while (source != null && source.isDirectory()) {
            path = source.getPath().resolve(GorOptions.DEFAULT_FOLDER_DICTIONARY_NAME).toString();
            source = fileReader.resolveUrl(path);
        }
        return source;
    }
}
