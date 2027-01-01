package org.gorpipe.gor.driver;

import org.gorpipe.gor.driver.providers.stream.StreamSourceIteratorFactory;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.ServiceLoader;

/**
 * Pins what ServiceLoader finds when all modules are present.  A provider that goes missing is otherwise only
 * noticed when someone opens an address or a file that needs it.  That the distribution has all the driver modules
 * is checked by the Gradle task checkModuleBoundaries, since the test classpath always has them.
 */
public class UTestInstalledProviders {

    @Test
    public void sourceProviders() {
        Assert.assertEquals(List.of(
                "org.gorpipe.azure.driver.AzureSourceProvider",
                "org.gorpipe.googlecloudstorage.driver.GoogleCloudStorageSourceProvider",
                "org.gorpipe.gor.driver.providers.rows.sources.db.DbSourceProvider",
                "org.gorpipe.gor.driver.providers.rows.sources.mem.MemSourceProvider",
                "org.gorpipe.gor.driver.providers.rows.sources.sql.SqlSourceProvider",
                "org.gorpipe.gor.driver.providers.stream.sources.file.FileSourceProvider",
                "org.gorpipe.gor.driver.providers.stream.sources.http.HTTPSourceProvider",
                "org.gorpipe.gor.driver.providers.stream.sources.mdr.MdrSourceProvider",
                "org.gorpipe.oci.driver.OCIObjectStorageSourceProvider",
                "org.gorpipe.s3.driver.S3SourceProvider",
                "org.gorpipe.s3.shared.S3GlobalSharedFileSourceProvider",
                "org.gorpipe.s3.shared.S3GlobalSharedSourceProvider",
                "org.gorpipe.s3.shared.S3ProjectDataFileSourceProvider",
                "org.gorpipe.s3.shared.S3ProjectDataSourceProvider",
                "org.gorpipe.s3.shared.S3ProjectSharedFileSourceProvider",
                "org.gorpipe.s3.shared.S3ProjectSharedProjectSourceProvider",
                "org.gorpipe.s3.shared.S3ProjectSharedSourceProvider",
                "org.gorpipe.s3.shared.S3RegionSharedFileSourceProvider",
                "org.gorpipe.s3.shared.S3RegionSharedSourceProvider"
        ), installed(SourceProvider.class));
    }

    @Test
    public void iteratorFactories() {
        Assert.assertEquals(List.of(
                "org.gorpipe.gor.driver.providers.stream.datatypes.bam.BamFileIteratorFactory",
                "org.gorpipe.gor.driver.providers.stream.datatypes.bgen.BGenFileIteratorFactory",
                "org.gorpipe.gor.driver.providers.stream.datatypes.cram.CramFileIteratorFactory",
                "org.gorpipe.gor.driver.providers.stream.datatypes.gor.GorIteratorFactory",
                "org.gorpipe.gor.driver.providers.stream.datatypes.gord.GordIteratorFactory",
                "org.gorpipe.gor.driver.providers.stream.datatypes.gorgz.GorGzIteratorFactory",
                "org.gorpipe.gor.driver.providers.stream.datatypes.gorp.GorpIteratorFactory",
                "org.gorpipe.gor.driver.providers.stream.datatypes.gorz.GorzIteratorFactory",
                "org.gorpipe.gor.driver.providers.stream.datatypes.nord.NordIteratorFactory",
                "org.gorpipe.gor.driver.providers.stream.datatypes.parquet.ParquetIteratorFactory",
                "org.gorpipe.gor.driver.providers.stream.datatypes.vcf.VcfIteratorFactory"
        ), installed(StreamSourceIteratorFactory.class));
    }

    private static List<String> installed(Class<?> service) {
        return ServiceLoader.load(service).stream().map(p -> p.type().getName()).sorted().toList();
    }
}
