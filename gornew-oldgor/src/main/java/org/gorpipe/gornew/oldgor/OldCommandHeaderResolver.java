package org.gorpipe.gornew.oldgor;

import gorsat.Commands.CommandInfo;
import gorsat.Commands.CommandParsingResult;
import org.gorpipe.gor.session.GorContext;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.logical.OldHeader;
import org.gorpipe.gornew.parser.OldCommandResolver;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Asks old gorpipe for the header a command gives, the way old gorpipe itself does when it sets a
 * query up: by initialising the command for the header it is handed.
 *
 * A command that returns no step only changes the header — RENAME, PREFIX — and passes rows on as
 * they come, so its header is marked header-only. A command that returns no header leaves the
 * input's.
 */
public class OldCommandHeaderResolver implements OldCommandResolver {

    /** The placeholder columns old gorpipe puts in front of NOR rows. */
    public static final List<String> NOR_PREFIX = List.of("ChromNOR", "PosNOR");

    private final GorContext gorContext;

    public OldCommandHeaderResolver(GorContext gorContext) {
        this.gorContext = gorContext;
    }

    @Override
    public OldHeader resolve(String command, List<String> inputHeader, boolean genomic, String args) {
        List<String> in = List.copyOf(inputHeader);
        boolean nor = !genomic;
        // Old gorpipe runs a command on NOR rows behind two placeholder columns, as if genomic.
        List<String> given = nor ? withNorPrefix(in) : in;
        String[] argsArr = CommandRegistryAdapter.splitArgs(args);
        CommandInfo info = CommandRegistryAdapter.lookup(command);
        CommandParsingResult result = info.init(gorContext, nor, String.join("\t", given), args, argsArr, null);
        boolean hasStep = result != null && result.step() != null;
        if (hasStep) CommandRegistryAdapter.discard(result.step());
        List<String> answered = result != null && result.header() != null && !result.header().isEmpty()
                ? Arrays.asList(result.header().split("\t"))
                : given;
        List<String> out = nor ? withoutNorPrefix(answered) : answered;
        boolean headerOnly = !hasStep && out.size() == in.size();
        if (headerOnly) return new OldHeader(in, out, true);
        Optional<OldCommandAdapters.Description> d =
                OldCommandAdapters.describe(command, in, out, args == null ? "" : args, given, nor);
        return d.isPresent()
                ? new OldHeader(in, out, false, d.get().from(), d.get().reads(), d.get().rows())
                : new OldHeader(in, out, false);
    }

    /** The header with old gorpipe's NOR placeholder columns in front. */
    static List<String> withNorPrefix(List<String> header) {
        List<String> out = new ArrayList<>(NOR_PREFIX.size() + header.size());
        out.addAll(NOR_PREFIX);
        out.addAll(header);
        return out;
    }

    public static List<String> withoutNorPrefix(List<String> header) {
        if (header.size() >= 2
                && header.get(0).equalsIgnoreCase(NOR_PREFIX.get(0))
                && header.get(1).equalsIgnoreCase(NOR_PREFIX.get(1))) {
            return header.subList(2, header.size());
        }
        return header;
    }

    /** The header an old command gives for {@code input}'s header. */
    public static OldHeader resolve(GorContext gorContext, String command, Schema input, String args) {
        List<String> names = new ArrayList<>(input.size());
        for (int i = 0; i < input.size(); i++) names.add(input.field(i).name());
        return new OldCommandHeaderResolver(gorContext).resolve(command, names, input.genomicOrdered(), args);
    }
}
