package org.gorpipe.gor.driver.providers.stream.sources.mdr;

import org.gorpipe.base.logging.LogRedaction;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record MdrUrlsResultItem(String document_id, String file_name, String url, List<MdrUrlsResultItem> grouped) {
    @Override
    public String toString() {
        // The url can be presigned: never print its query string.
        return "MdrUrlsResultItem[document_id=" + document_id + ", file_name=" + file_name + ", url="
                + LogRedaction.withoutUserInfoOrQuery(url) + ", grouped=" + grouped + "]";
    }
}
