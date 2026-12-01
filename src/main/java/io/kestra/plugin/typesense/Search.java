package io.kestra.plugin.typesense;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URI;

import org.slf4j.Logger;
import org.typesense.api.Client;
import org.typesense.model.SearchParameters;
import org.typesense.model.SearchResult;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.FileSerde;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import reactor.core.publisher.Flux;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Search documents in Typesense",
    description = "Runs a full-text/queryBy search on a collection and stores the results as an Amazon ION file in internal storage."
)
@Plugin(
    examples = {
        @io.kestra.core.models.annotations.Example(
            title = "Search documents",
            full = true,
            code = {
                """
                    id: typesense_search
                    namespace: company.team

                    tasks:
                      - id: search
                        type: io.kestra.plugin.typesense.Search
                        apiKey: "{{ secret('TYPESENSE_API_KEY') }}"
                        port: 8108
                        host: localhost
                        collection: Countries
                        query: Paris
                        queryBy: capital
                        filter: "countryName: [France, England]"
                        sortBy: "gdp:desc"
                    """
            }
        ),
        @io.kestra.core.models.annotations.Example(
            title = "Search documents through an authenticated HTTP proxy",
            full = true,
            code = {
                """
                    id: typesense_search_proxy
                    namespace: company.team

                    tasks:
                      - id: search
                        type: io.kestra.plugin.typesense.Search
                        apiKey: "{{ secret('TYPESENSE_API_KEY') }}"
                        port: 8108
                        host: typesense.internal
                        collection: Countries
                        query: Paris
                        queryBy: capital
                        proxy:
                          type: HTTP
                          address: proxy.example.com
                          port: 3128
                          username: proxy-user
                          password: "{{ secret('PROXY_PASSWORD') }}"
                    """
            }
        )
    }
)
public class Search extends AbstractTypesenseTask implements RunnableTask<Search.Output> {

    @Schema(
        title = "Search query",
        description = "Free-text query string sent as `q` to Typesense. Required."
    )
    @NotNull
    @PluginProperty(group = "main")
    protected Property<String> query;

    @Schema(
        title = "Query fields",
        description = "Comma-separated collection fields used for `query_by`. Order matters for tie-breaking.",
        example = "country, capital"
    )
    @NotNull
    @PluginProperty(group = "main")
    protected Property<String> queryBy;

    @Schema(
        title = "Filter expression",
        description = "Optional `filter_by` clause to pre-filter results."
    )
    @PluginProperty(group = "processing")
    protected Property<String> filter;

    @Schema(
        title = "Sort expression",
        description = "Optional `sort_by` clause. Example: `gdp:desc`."
    )
    @PluginProperty(group = "processing")
    protected Property<String> sortBy;

    @Override
    public Output run(RunContext runContext) throws Exception {
        Client client = getClient(runContext);
        SearchParameters searchParameters = buildSearchParam(runContext);
        Logger logger = runContext.logger();
        logger.debug("Search with query: {}", searchParameters);
        SearchResult searchResult = client.collections(renderCollection(runContext)).documents()
            .search(searchParameters);
        return generateOutput(runContext, searchResult);
    }

    protected SearchParameters buildSearchParam(RunContext runContext)
        throws IllegalVariableEvaluationException {
        return new SearchParameters()
            .q(renderString(query, runContext))
            .queryBy(renderString(queryBy, runContext))
            .filterBy(runContext.render(filter).as(String.class).orElse(""))
            .sortBy(runContext.render(sortBy).as(String.class).orElse(""));
    }

    protected static Output generateOutput(RunContext runContext, SearchResult searchResult)
        throws IOException {
        File tempFile = runContext.workingDir().createTempFile(".ion").toFile();
        try (var output = new BufferedOutputStream(new FileOutputStream(tempFile), FileSerde.BUFFER_SIZE)) {
            FileSerde.writeAll(output, Flux.just(searchResult)).blockOptional();

            return Output.builder()
                .uri(runContext.storage().putFile(tempFile))
                .totalHits(searchResult.getFound())
                .build();
        }
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {

        @Schema(title = "Results URI", description = "Storage URI of the Amazon ION results file.")
        private final URI uri;
        @Schema(title = "Hit count", description = "Number of documents returned by Typesense for this search.")
        private final Integer totalHits;
    }

}
