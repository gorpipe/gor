package org.gorpipe.gor.cli.link;

import org.gorpipe.gor.cli.HelpOptions;
import org.gorpipe.gor.driver.linkfile.LinkFile;
import org.gorpipe.gor.model.DriverBackedFileReader;
import org.gorpipe.util.DateUtils;
import picocli.CommandLine;

import java.io.IOException;
import java.time.Instant;

@CommandLine.Command(name = "rollback",
        header = "Rollback link file entries.",
        description = "Rollback the latest entry or rollback entries newer than a given date.")
public class LinkRollbackCommand extends HelpOptions implements Runnable {

    @CommandLine.Parameters(index = "0", paramLabel = "LINK_FILE", description = "Path to the link file to rollback.")
    private String linkFilePath;

    @CommandLine.Option(names = {"-d", "--date"}, paramLabel = "DATE",
            description = "ISO-8601 date/time or epoch milliseconds to rollback to (entries newer than this are removed).")
    private String rollbackDate;

    @CommandLine.ParentCommand
    private LinkCommand mainCmd;

    @Override
    public void run() {
        var normalizedLinkPath = LinkFile.validateAndUpdateLinkFileName(linkFilePath);
        try {
            var linkFile = LinkFile.load(LinkStreamSourceProvider.resolve(normalizedLinkPath, mainCmd.getSecurityContext(), mainCmd.getProjectRoot(),  true, this));
            var result = rollbackDate == null
                    ? linkFile.rollbackLatest()
                    : new LinkFile.RollbackResult(linkFile.rollbackToTimestamp(parseDate(rollbackDate)), 0);
            if (result.equals(LinkFile.RollbackResult.NOTHING)) {
                throw new CommandLine.ParameterException(new CommandLine(this),
                        "No entries were removed. Link file may already be at the requested state.");
            }
            linkFile.save(new DriverBackedFileReader(mainCmd.getSecurityContext(), mainCmd.getProjectRoot()));
            if (result.entryRemoved()) {
                System.err.printf("Rolled back link file %s%n", normalizedLinkPath);
            } else {
                System.err.printf("Undid %d identical update(s) of link file %s, target unchanged%n",
                        result.identicalUpdatesUndone(), normalizedLinkPath);
            }
        } catch (IOException e) {
            throw new CommandLine.ExecutionException(new CommandLine(this),
                    "Failed to load link file: " + normalizedLinkPath, e);
        }
    }

    private long parseDate(String dateValue) {
        try {
            Instant instant = DateUtils.parseDateISOEpoch(dateValue, true);
            return instant.toEpochMilli();
        } catch (Exception e) {
            throw new CommandLine.ParameterException(new CommandLine(this),
                    "Invalid date value: " + dateValue, e);
        }
    }
}

