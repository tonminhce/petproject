package com.shop.searchservice.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.shop.searchservice.support.AbstractSearchIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

class SearchIndexProvisioningIT extends AbstractSearchIntegrationTest {

    @Autowired
    private ElasticsearchClient client;

    @Autowired
    private IndexProvisioner indexProvisioner;

    @Test
    void provisionsTemplateIndexAndAlias() throws Exception {
        String generation = currentGeneration();

        assertThat(generation).matches("products-v\\d+");
        assertThat(client.indices().exists(e -> e.index(generation)).value()).isTrue();
        assertThat(client.indices().existsIndexTemplate(t -> t.name("products-template")).value()).isTrue();
    }

    @Test
    void indexesAreProvisionedWithAReplicaByDefault() throws Exception {
        String generation = currentGeneration();
        String replicas = client.indices().getSettings(g -> g.index(generation))
            .get(generation).settings().index().numberOfReplicas();

        assertThat(replicas).isEqualTo("1");
    }

    @Test
    void provisioningReRunIsIdempotent() throws Exception {
        String before = currentGeneration();

        indexProvisioner.provision();

        assertThat(currentGeneration()).isEqualTo(before);
        assertThat(client.indices().exists(e -> e.index(before)).value()).isTrue();
        assertThat(client.indices().existsIndexTemplate(t -> t.name("products-template")).value()).isTrue();
    }

    private String currentGeneration() throws IOException {
        var aliases = client.indices().getAlias(g -> g.name(IndexProvisioner.ALIAS)).aliases();
        assertThat(aliases).hasSize(1);
        return aliases.keySet().iterator().next();
    }
}
