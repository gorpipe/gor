package org.gorpipe.gor.cli.link;

import org.gorpipe.gor.cli.HelpOptions;
import org.gorpipe.gor.driver.linkfile.LinkFile;
import org.gorpipe.gor.model.DriverBackedFileReader;
import org.gorpipe.gor.util.StringUtil;
import org.gorpipe.util.Strings;
import picocli.CommandLine;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

@CommandLine.Command(name = "update",
        header = "Append a new entry to a link file.",
        description = "Append a new entry to a link file, creating the file if needed.")
public class LinkUpdateCommand extends HelpOptions implements Runnable {

    @CommandLine.Parameters(index = "0", paramLabel = "LINK_FILE", description = "Path to the link file to update.")
    private String linkFilePath;

    @CommandLine.Parameters(index = "1", paramLabel = "LINK_VALUE", description = "Value to add to the link file (file path, URL or query).")
    private String linkValue;

    @CommandLine.Option(names = {"-m", "--md5"}, paramLabel = "MD5",
            description = "MD5 checksum to associate with the new link entry.")
    private String entryMd5;

    @CommandLine.Option(names = {"-i", "--info"}, paramLabel = "INFO",
            description = "Free-form info string to store with the new link entry.")
    private String entryInfo;

    @SuppressWarnings("MismatchedQueryAndUpdateOfCollection")
    @CommandLine.Option(names = {"-h", "--header"}, paramLabel = "KEY=VALUE",
            description = "Header property to upsert in the link file metadata. Repeatable.",
            mapFallbackValue = "")
    private final Map<String, String> headerParams = new LinkedHashMap<>();

    @CommandLine.ParentCommand
    private LinkCommand mainCmd;

    @Override
    public void run() {
        var normalizedLinkPath = LinkFile.validateAndUpdateLinkFileName(linkFilePath);
        try {
            var reader = new DriverBackedFileReader(mainCmd.getSecurityContext(), mainCmd.getProjectRoot());
            var linkFile = LinkFile.loadV1(LinkStreamSourceProvider.resolve(normalizedLinkPath, mainCmd.getSecurityContext(), mainCmd.getProjectRoot(),  true, this));
            applyHeaders(linkFile);
            linkFile.appendEntry(linkValue, entryMd5, StringUtil.trimQuotes(entryInfo), reader);
            linkFile.save(reader);
            System.err.println(describeUpdate(normalizedLinkPath, linkValue, linkFile.getLastAppend()));
        } catch (IOException e) {
            throw new CommandLine.ExecutionException(new CommandLine(this),
                    "Failed to load or create link file: " + normalizedLinkPath, e);
        }
    }

    static String describeUpdate(String linkPath, String linkValue, LinkFile.AppendResult result) {
        if (!result.dataReused()) {
            return "Updated link file %s with %s".formatted(linkPath, linkValue);
        }
        var msg = new StringBuilder("Updated link file %s: %s has the same MD5 as existing data".formatted(linkPath, linkValue));
        if (result.reusedUrl() != null) {
            msg.append(", the link points at ").append(result.reusedUrl());
        }
        if (result.deletedUrl() != null) {
            msg.append(", deleted ").append(result.deletedUrl()).append(" (DATA_LIFECYCLE_MANAGED link)");
        }
        return msg.toString();
    }

    private void applyHeaders(LinkFile linkFile) {
        for (var entry : headerParams.entrySet()) {
            var key = entry.getKey();
            var value = entry.getValue();
            if (Strings.isNullOrEmpty(key)) {
                continue;
            }
            linkFile.getMeta().setProperty(key.trim().toUpperCase(), value != null ? value.trim() : "");
        }
    }
}

