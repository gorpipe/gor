package org.gorpipe.gor.table;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import org.gorpipe.gor.model.FileReader;
import org.gorpipe.util.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.time.Duration;

public abstract class TableCache<T extends Table> {

    private static final Logger log = LoggerFactory.getLogger(TableCache.class);

    public static final boolean useCache = Boolean.parseBoolean(System.getProperty("gor.dictionary.cache.active", "true"));

    final protected Cache<String, T> dictCache = Caffeine.newBuilder()
            .maximumSize(Long.getLong("gor.dictionary.cache.maxsize", 64L))
            .expireAfterAccess(Duration.ofHours(Long.getLong("gor.dictionary.cache.ttl.hours", 12L)))
            .softValues()
            .recordStats()
            .build();   //A map from dictionaries to the cache objects.

    abstract protected T createTable(String path, FileReader fileReader);

    public T getOrCreateTable(String path, FileReader fileReader) throws IOException {
        return getOrCreateTable(path, fileReader, useCache);
    }

    public T getOrCreateTable(String path, FileReader fileReader, boolean useCache) throws IOException {
        return getTable(path, fileReader, useCache);
    }

    public synchronized T getTable(String path, FileReader fileReader) {
        return getTable(path, fileReader, useCache);
    }

    public synchronized T getTable(String path, FileReader fileReader, boolean useCache) {
        // The dict is lazy loaded so the only cost is finding the id.
        T dict = createTable(path, fileReader);

        if (useCache) {
            String uniqueID = dict.getId();
            var key = dictCacheKeyFromPathAndRoot(path, fileReader);
            if (Strings.isNullOrEmpty(uniqueID)) {
                dictCache.invalidate(key);
                return dict;
            } else {
                T dictFromCache = dictCache.getIfPresent(key);
                if (dictFromCache == null || !dictFromCache.getId().equals(uniqueID)) {
                    dictCache.put(key, dict);
                    return dict;
                } else {
                    return dictFromCache;
                }
            }
        } else {
            return dict;
        }
    }

    public CacheStats stats() {
        return dictCache.stats();
    }

    public long estimatedSize() {
        return dictCache.estimatedSize();
    }

    public void cleanUp() {
        dictCache.cleanUp();
    }

    public synchronized void updateCache(T table) {
        String uniqueID = table.getId();
        var key = dictCacheKeyFromPathAndRoot(table.getPath(), table.getFileReader());
        if (uniqueID == null || uniqueID.equals("")) {
            log.warn("Trying to put table with non unique id ({}) into cache", uniqueID);
        } else {
            dictCache.put(key, table);
        }
    }

    protected String dictCacheKeyFromPathAndRoot(String path, FileReader fileReader) {
        // Per project root: a table resolves its entries against the root of the reader that loaded it.
        return fileReader.resolveUrl(path).getFullPath() + "|" + fileReader.getCommonRoot();
    }
}
