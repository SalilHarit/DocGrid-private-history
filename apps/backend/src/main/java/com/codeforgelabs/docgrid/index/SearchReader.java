package com.codeforgelabs.docgrid.index;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Separate managed pool; deliberately not a DataSource bean or fallback to app privileges. */
@Component
@Profile("dev")
@ConditionalOnProperty(name="docgrid.search.enabled",havingValue="true")
public final class SearchReader {
    private final HikariDataSource pool;
    private final IndexSearchRepository search;
    private final IndexComparisonRepository comparison;
    private final RedisSearchCandidateCache cache;

    public SearchReader(@Value("${spring.datasource.url}") String url,
            @Value("${DOCGRID_DB_SEARCH_PASSWORD:}") String password,
            ObjectProvider<RedisSearchCandidateCache> cacheProvider) {
        this.cache=cacheProvider.getIfAvailable();
        if(password.length()<32)throw new IllegalArgumentException("Search reader credential required");
        var config=new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername("docgrid_search_reader");
        config.setPassword(password);
        config.setPoolName("docgrid-search-reader");
        config.setMaximumPoolSize(2);
        config.setMinimumIdle(0);
        config.setReadOnly(true);
        config.setConnectionTimeout(3000);
        config.setValidationTimeout(1000);
        config.setInitializationFailTimeout(-1);
        config.addDataSourceProperty("connectTimeout","3");
        config.addDataSourceProperty("socketTimeout","8");
        pool=new HikariDataSource(config);
        search=new IndexSearchRepository(pool);
        comparison=new IndexComparisonRepository(pool);
    }
    public List<IndexSearchRepository.Hit> find(UUID workspace,UUID owner,String query,int limit){
        return cache==null ? search.find(workspace,owner,query,limit)
            : cache.find(workspace,owner,search.generation(workspace,owner),query,limit,()->search.find(workspace,owner,query,limit));
    }
    public IndexComparisonRepository.Comparison compare(UUID workspace,UUID owner,
            IndexComparisonRepository.Reference left,IndexComparisonRepository.Reference right){
        return comparison.compare(workspace,owner,left,right);
    }
    @PreDestroy public void close(){pool.close();}
}
