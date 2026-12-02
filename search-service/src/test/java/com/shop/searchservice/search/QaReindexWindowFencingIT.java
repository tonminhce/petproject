package com.shop.searchservice.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.shop.searchservice.support.AbstractSearchIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

class QaReindexWindowFencingIT extends AbstractSearchIntegrationTest {

    @Autowired ElasticsearchClient client;

    @Test
    void closeOfSupersededWindowMustNotRemoveSuccessorWindow() {
        ReindexWindow runA = new ReindexWindow(client);
        ReindexWindow runB = new ReindexWindow(client);
        ReindexWindow.Window a = runA.open("products-vqa-a");
        ReindexWindow.Window b = runB.open("products-vqa-b");
        try {
            assertThat(runA.renew(a)).as("superseded run must not renew").isFalse();
            runA.close(a);
            assertThat(runB.current()).as("A close must not remove B live window").contains(b);
            assertThat(runB.renew(b)).as("successor renewal after A close").isTrue();
        } finally {
            runB.close(b);
        }
    }
}
