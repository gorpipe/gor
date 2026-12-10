/*
 *  BEGIN_COPYRIGHT
 *
 *  Copyright (C) 2011-2013 deCODE genetics Inc.
 *  Copyright (C) 2013-2019 WuXi NextCode Inc.
 *  All Rights Reserved.
 *
 *  GORpipe is free software: you can redistribute it and/or modify
 *  it under the terms of the AFFERO GNU General Public License as published by
 *  the Free Software Foundation.
 *
 *  GORpipe is distributed "AS-IS" AND WITHOUT ANY WARRANTY OF ANY KIND,
 *  INCLUDING ANY IMPLIED WARRANTY OF MERCHANTABILITY,
 *  NON-INFRINGEMENT, OR FITNESS FOR A PARTICULAR PURPOSE. See
 *  the AFFERO GNU General Public License for the complete license terms.
 *
 *  You should have received a copy of the AFFERO GNU General Public License
 *  along with GORpipe.  If not, see <http://www.gnu.org/licenses/agpl-3.0.html>
 *
 *  END_COPYRIGHT
 */

package gorsat.process;

import gorsat.Iterators.NorInputSource;
import org.gorpipe.exceptions.GorDataException;
import org.gorpipe.exceptions.GorSystemException;
import org.gorpipe.gor.driver.providers.stream.datatypes.DictionaryReloadMetrics;
import org.gorpipe.gor.model.*;
import org.gorpipe.gor.session.GorSession;
import org.gorpipe.gor.table.NorDictionaryTable;
import org.gorpipe.gor.table.provider.SelectedSource;
import org.gorpipe.gor.table.util.PathUtils;
import org.gorpipe.gor.table.view.TableView;
import org.gorpipe.gor.util.DataUtil;
import org.gorpipe.model.gor.RowObj;
import org.gorpipe.gor.util.StringUtil;

import java.io.File;
import java.io.IOException;
import java.util.*;


/**
 * <p>Iterator to access data from a nor dictionary file.
 *
 * <p>Nor dictionary file is a file to tag mapping where the iterator represents the data as a continuous stream. The nor
 * dictionary iterator supports filtering from an input filter array. An empty filter array indicates no filter. Results
 * from the nor dictionary iterator contains the original source plus a source column which contains the originating tag
 * for the row. Filters can be silenced and a custom source column name can be applied. All files in the nor dictionary
 * are relative to the dictionary file unless a full path is specified.
 *
 * <p>Nor dictionary supports header which starts with #. All lines starting with # are ignored from the dictionary. All
 * header entries starting with ##[key]=[value] are treated as key value pairs. Nord files support the 'Source' keyword
 * for naming the source column. If no Source reference is set in the nor dictionary file or no source is set with the
 * -s option, the source column is not shown.
 *
 * <p>Example of a nor dictionary:
 *
 *
 * <p>##Source=phenotype
 * <p>#Source\tTag\n
 * <p>./nor/file1.tsv\tPatient_1\n
 * <p>./nor/file2.tsv\tPatient_2\n
 * <p>./nor/file3.tsv\tPatient_3\n
 * <p>#./nor/file4.tsv\tPatient_4\n   -&gt; Ignored
 *
 * <p>Nor dictionaries do not support bucketization as there only one file open at a time.
 *
 */
public class NordIterator extends GenomicIteratorBase {

    private final TableView nordDict;
    private String sourceColumnName;
    private FileReader fileReader;
    private final boolean ignoreMissingEntries;
    private final boolean forceReadOfHeader;
    private final boolean countReload;
    private boolean addSourceColumn;
    private GenomicIterator activeIterator;
    private Iterator<SelectedSource> nordEntriesIterator;
    private SelectedSource activeEntry = null;
    String[] filterEntries;

    private GorSession gorSession;
    private final Set<String> nestedIterators;
    private long loadStart = -1;

    /**
     * Nor dictionary constructor. Creates an instance of nor dictionary iterator, see class description.
     *
     * @param nordDict              Nor dictionary file object
     * @param sourceColumnName      Name of the ouput source column
     * @param ignoreMissingEntries  Indicates if missing entries should be ignored or not. Not ignoring missing entries
     *                              will throw a parsing exception.
     * @param forceReadOfHeader     Force the read of headers in the source files.
     */
    public NordIterator(NorDictionaryTable nordDict,
                        String[] filterEntries,
                        String sourceColumnName,
                        boolean ignoreMissingEntries,
                        boolean forceReadOfHeader) {
        this(NordSource.of(nordDict, filterEntries, ignoreMissingEntries), filterEntries, sourceColumnName, ignoreMissingEntries, forceReadOfHeader, false);
    }

    /**
     * @param countReload the table is read from a .nord file: count its load as a dictionary reload (ENGKNOW-4386).
     *                    False for a table built in memory, e.g. from the file list of {@code nor a.tsv b.tsv}.
     */
    public NordIterator(TableView nordDict,
                        String[] filterEntries,
                        String sourceColumnName,
                        boolean ignoreMissingEntries,
                        boolean forceReadOfHeader,
                        boolean countReload) {
        this(nordDict, filterEntries, sourceColumnName, ignoreMissingEntries, forceReadOfHeader, countReload, new HashSet<>());
    }

    private NordIterator(TableView nordDict,
                         String[] filterEntries,
                         String sourceColumnName,
                         boolean ignoreMissingEntries,
                         boolean forceReadOfHeader,
                         boolean countReload,
                         Set<String> nestedIterators) {
        this.nordDict = nordDict;
        this.countReload = countReload;
        this.filterEntries = filterEntries;
        this.ignoreMissingEntries = ignoreMissingEntries;
        this.forceReadOfHeader = forceReadOfHeader;
        this.sourceColumnName = sourceColumnName;
        this.nestedIterators = nestedIterators;
    }

    /**
     * When the table's load started ({@link System#nanoTime()}), for the reload time: the caller built the table
     * before this iterator.  Without it the time starts in {@link #init}.
     */
    public NordIterator loadStartedAt(long nanoTime) {
        this.loadStart = nanoTime;
        return this;
    }

    @Override
    public void close() {
        if (activeIterator != null) {
            activeIterator.close();
            activeIterator = null;
        }
    }

    @Override
    public boolean hasNext() {
        while (activeIterator == null || !activeIterator.hasNext()) {
            // Note that we do this in a loop to handle potentially empty files in the middle of the dict
            if(!prepareNextIterator()) {
                return false;
            }
        }

        return activeIterator != null && activeIterator.hasNext();
    }

    @Override
    public Row next() {
        if (activeIterator != null && activeIterator.hasNext()) {
             String extraColumn = "";
             if (this.nordDict.lineFilter() && addSourceColumn) extraColumn = "\t" + activeEntry.alias();

             return RowObj.StoR(activeIterator.next() + extraColumn);
        }

        return null;
    }

    @Override
    public boolean seek(String seekChr, int seekPos) {
        throw new GorSystemException("Nor dictionary iterator does not support seek", null);
    }

    public void init(GorSession session) {

        gorSession = session;
        this.fileReader = gorSession.getProjectContext().getFileReader();

        addToNested(nordDict.path());


        if (StringUtil.isEmpty(this.sourceColumnName)) {
            this.sourceColumnName = nordDict.sourceColumn();
        }

        // A table file is loaded per query, so every .nord read from the file is a reload (ENGKNOW-4386), also when the
        // selection fails after the load (an unknown tag, a missing entry); a table provider's selection is served, not
        // loaded.
        long start = loadStart >= 0 ? loadStart : System.nanoTime();
        List<SelectedSource> entries;
        try {
            entries = nordDict.sources();
        } finally {
            if (countReload && nordDict.loadedFromFile()
                    && !DictionaryReloadMetrics.inQueryCache(session, nordDict.path())) {
                DictionaryReloadMetrics.reload(session, DictionaryReloadMetrics.NORD, System.nanoTime() - start);
            }
        }

        if (nordDict.columns() != null && nordDict.columns().length > 0) {
            setHeader(addOptionalSourceColumn("ChromNOR\tPosNOR\t" +  String.join("\t", nordDict.columns())));
        }

        nordEntriesIterator = entries.iterator();

        prepareNextIterator();
    }

    private void addToNested(String filename) {
        try {
            File file = new File(filename);
            String canonicalPath = file.getCanonicalPath();
            if (!nestedIterators.contains(canonicalPath)) {
                nestedIterators.add(canonicalPath);
            } else {
                String message = String.format("Recursion detected in nested nor dictionary: %s", filename);
                throw new GorDataException(message);
            }
        } catch (IOException e) {
            // Don't care
        }
    }

    private boolean prepareNextIterator() {
        // Close the active file iterator
        close();

        if (nordEntriesIterator.hasNext()) {

            // Read the next nord entry
            activeEntry = nordEntriesIterator.next();

            // Get the file path from entry
            String fileName = PathUtils.resolve(nordDict.rootPath(), activeEntry.content());
            if (DataUtil.isNord(fileName)) {
                long nestedLoadStart = System.nanoTime();
                var newnordDict = NordSource.open(fileName, this.fileReader, filterEntries, ignoreMissingEntries, gorSession.getRequestId());
                activeIterator = new NordIterator(newnordDict, filterEntries, "", ignoreMissingEntries, forceReadOfHeader, true, nestedIterators)
                        .loadStartedAt(nestedLoadStart);
            } else {
                activeIterator = new NorInputSource(fileName, this.fileReader, false, this.forceReadOfHeader, 0, false, false, true);
            }
            activeIterator.init(gorSession);

            // Test header
            try {
                getHeaderFromIterator(this.activeIterator);
            } catch (Exception e) {
                close();
                throw e;
            }
            return true;
        } else {
            return false;
        }
    }

    private void getHeaderFromIterator(GenomicIterator inputSource) {
        String iteratorHeader = inputSource.getHeader();
        if(iteratorHeader.isEmpty()) {
            throw new GorDataException("Missing header for: " + activeEntry.alias());
        }
        iteratorHeader = addOptionalSourceColumn(iteratorHeader);
        String expectedHeader = getHeader();

        if (getHeader().isEmpty()) {
            setHeader(iteratorHeader);
        } else if (nordDict.validateFiles() && !iteratorHeader.equalsIgnoreCase(expectedHeader)) {
            String message = String.format("Headers do not match between dictionary files for: %s\n" +
                    "Expected header: %s\n" +
                    "     Got header: %s", activeEntry.alias(), expectedHeader, iteratorHeader);
            throw new GorDataException(message);
        }
    }

    private String addOptionalSourceColumn(String iteratorHeader) {
        this.addSourceColumn = false;
        if (!iteratorHeader.contains("\t" + this.sourceColumnName)) {
            if (this.nordDict.lineFilter()) iteratorHeader += "\t" + this.sourceColumnName;
            this.addSourceColumn = true;
        }
        return iteratorHeader;
    }
}
