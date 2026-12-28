package org.gorpipe.gor.table;

import org.gorpipe.base.logging.LogRedaction;
import gorsat.process.CLIGorExecutionEngine;
import gorsat.process.PipeOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;

import static org.apache.commons.io.output.NullOutputStream.NULL_OUTPUT_STREAM;

public class GorPipeUtils {

    private static final Logger log = LoggerFactory.getLogger(GorPipeUtils.class);

    /**
     * Execute gor command for the side effects (all output will be ignored).
     *
     * Useful for running gor pipe commands with write.
     *
     * TODO: This would be better handled by a special executionEngine but until then we will just work with the CLIGorExecutionEngine.
     *
     * @param gorPipeCommand
     */
    public static void executeGorPipeForSideEffects(String gorPipeCommand, int workers, String gorroot, String securityContext) {
        List<String> argsList = new ArrayList<>();
        argsList.add(gorPipeCommand);
        argsList.add("-workers");
        argsList.add(String.valueOf(workers));
        if (gorroot != null) {
            argsList.add("-gorroot");
            argsList.add(gorroot);
        }
        String[] args = argsList.toArray(new String[argsList.size()]);

        log.trace("Calling gor command with command args: {}", redactedArgs(args));

        PipeOptions options = new PipeOptions();
        options.parseOptions(args);

        try (PrintStream newPrintStream = new PrintStream(NULL_OUTPUT_STREAM)){
            CLIGorExecutionEngine engine = new CLIGorExecutionEngine(options, null, securityContext, newPrintStream);
            engine.execute();
        } catch (Exception e) {
            log.error("Calling gor command failed.  Command args: {} failed", redactedArgs(args));
            throw e;
        }
    }




    private static String redactedArgs(String[] args) {
        return java.util.Arrays.stream(args).map(LogRedaction::scrub).collect(java.util.stream.Collectors.joining(" "));
    }
}
