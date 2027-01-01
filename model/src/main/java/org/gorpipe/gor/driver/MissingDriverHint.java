package org.gorpipe.gor.driver;

import org.gorpipe.gor.driver.meta.SourceType;

import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * Tells which module to add when no driver is found for the address of a cloud we have a driver for.
 */
final class MissingDriverHint {

    private record Driver(String module, String sourceTypeName, List<String> schemes) {}

    private static final List<Driver> DRIVERS = List.of(
            new Driver("gor-drivers-s3", "S3",
                    List.of("s3:", "s3data:", "s3datafile:", "s3region:", "s3regionfile:", "s3global:", "s3globalfile:")),
            new Driver("gor-drivers-oci", "OCI", List.of("oci:", "oc:")),
            new Driver("gor-drivers-gcs", "GOOGLECLOUDSTORAGE", List.of("gs:")),
            new Driver("gor-drivers-azure", "AZURE", List.of("az:"))
    );

    private MissingDriverHint() {}

    /**
     * @param file       the address no driver was found for.
     * @param registered the source types that do have a driver.
     * @return text to append to the error message, empty if no module would help.
     */
    static String forFile(String file, Collection<SourceType> registered) {
        String lowerCaseFile = file.toLowerCase(Locale.ROOT);
        for (Driver driver : DRIVERS) {
            if (driver.schemes().stream().anyMatch(lowerCaseFile::startsWith)) {
                boolean installed = registered.stream().anyMatch(type -> type.getName().equals(driver.sourceTypeName()));
                return installed ? "" : String.format(". Add the module %s to read it.", driver.module());
            }
        }
        return "";
    }
}
