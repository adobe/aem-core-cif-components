/*~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
 ~ Copyright 2019 Adobe
 ~
 ~ Licensed under the Apache License, Version 2.0 (the "License");
 ~ you may not use this file except in compliance with the License.
 ~ You may obtain a copy of the License at
 ~
 ~     http://www.apache.org/licenses/LICENSE-2.0
 ~
 ~ Unless required by applicable law or agreed to in writing, software
 ~ distributed under the License is distributed on an "AS IS" BASIS,
 ~ WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 ~ See the License for the specific language governing permissions and
 ~ limitations under the License.
 ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~*/
package com.adobe.cq.commerce.core.search.internal.services;

import java.io.IOException;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.apache.commons.lang3.tuple.Pair;
import org.apache.http.HttpStatus;
import org.apache.http.client.ResponseHandler;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.osgi.services.HttpClientBuilderFactory;
import org.apache.sling.api.SlingHttpServletRequest;
import org.apache.sling.api.resource.Resource;
import org.apache.sling.api.resource.ValueMap;
import org.apache.sling.api.wrappers.ValueMapDecorator;
import org.apache.sling.testing.mock.osgi.MockOsgi;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.runners.MockitoJUnitRunner;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.adobe.cq.commerce.core.MockHttpClientBuilderFactory;
import com.adobe.cq.commerce.core.components.services.ComponentsConfiguration;
import com.adobe.cq.commerce.core.search.models.FilterAttributeMetadata;
import com.adobe.cq.commerce.core.testing.GraphqlQueryMatcher;
import com.adobe.cq.commerce.core.testing.Utils;
import com.adobe.cq.commerce.graphql.client.GraphqlClient;
import com.adobe.cq.commerce.graphql.client.GraphqlRequest;
import com.adobe.cq.commerce.graphql.client.GraphqlResponse;
import com.adobe.cq.commerce.graphql.client.impl.GraphqlClientImpl;
import com.adobe.cq.commerce.magento.graphql.Query;
import com.adobe.cq.commerce.magento.graphql.__InputValue;
import com.adobe.cq.commerce.magento.graphql.__Type;
import com.adobe.cq.commerce.magento.graphql.gson.Error;
import com.adobe.cq.commerce.magento.graphql.gson.QueryDeserializer;
import com.day.cq.wcm.api.Page;
import com.google.common.base.Function;
import com.google.common.collect.ImmutableMap;
import com.google.gson.reflect.TypeToken;
import io.wcm.testing.mock.aem.junit.AemContext;

import static com.adobe.cq.commerce.core.testing.TestContext.buildAemContext;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Matchers.any;
import static org.mockito.Matchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@RunWith(MockitoJUnitRunner.class)
public class SearchFilterServiceImplTest {

    @Rule
    public final AemContext context = buildAemContext("/context/jcr-content.json")
        .<AemContext>afterSetUp(context -> {
            context.registerAdapter(Resource.class, ComponentsConfiguration.class,
                (Function<Resource, ComponentsConfiguration>) input -> MOCK_CONFIGURATION_OBJECT);
        })
        .build();

    private static final ValueMap MOCK_CONFIGURATION = new ValueMapDecorator(ImmutableMap.of("cq:graphqlClient", "default", "magentoStore",
        "my-store", "enableUIDSupport", "true"));
    private static final ComponentsConfiguration MOCK_CONFIGURATION_OBJECT = new ComponentsConfiguration(MOCK_CONFIGURATION);

    private static final String PAGE = "/content/pageA";
    private static final String EQUAL = "FilterEqualTypeInput";
    private static final String RANGE = "FilterRangeTypeInput";
    private static final String MATCH = "FilterMatchTypeInput";
    private static final String INTROSPECTION_NOT_ALLOWED = "GraphQL introspection is not allowed, but the query contained __schema or "
        + "__type";
    private static final Map<String, String> STATIC_FILTERS = ImmutableMap.of("category_uid", EQUAL, "category_id", EQUAL,
        "category_url_path", EQUAL, "url_key", EQUAL, "sku", EQUAL);

    @Mock
    CloseableHttpClient httpClient;

    SearchFilterServiceImpl searchFilterServiceUnderTest;
    Page page;
    Resource pageResource;
    GraphqlClient graphqlClient;
    private Logger logger;
    private Level originalLevel;
    private ListAppender<ILoggingEvent> appender;

    @Before
    public void setup() throws IOException {
        searchFilterServiceUnderTest = context.registerInjectActivateService(new SearchFilterServiceImpl());
        context.registerService(HttpClientBuilderFactory.class, new MockHttpClientBuilderFactory(httpClient));

        graphqlClient = new GraphqlClientImpl();

        // Create additionalConfig map
        Map<String, Object> additionalConfig = new HashMap<>();
        additionalConfig.put("httpMethod", "GET");
        Utils.registerGraphqlClient(context, graphqlClient, additionalConfig);

        Utils.setupHttpResponse("graphql/magento-graphql-introspection-result.json", httpClient, HttpStatus.SC_OK, "{__type");
        Utils.setupHttpResponse("graphql/magento-graphql-attributes-result.json", httpClient, HttpStatus.SC_OK, "{customAttributeMetadata");

        page = Mockito.spy(context.currentPage(PAGE));
        pageResource = Mockito.spy(page.adaptTo(Resource.class));
        when(page.adaptTo(Resource.class)).thenReturn(pageResource);

        logger = (Logger) LoggerFactory.getLogger(SearchFilterServiceImpl.class);
        originalLevel = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @After
    public void tearDown() {
        logger.detachAppender(appender);
        appender.stop();
        logger.setLevel(originalLevel);
    }

    @Test
    public void testRetrieveMetadata() throws IOException {
        context.registerAdapter(Resource.class, GraphqlClient.class, (Function<Resource, GraphqlClient>) input -> input.getValueMap().get(
            "cq:graphqlClient") != null ? graphqlClient : null);

        final List<FilterAttributeMetadata> filterAttributeMetadata = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFilters(page);

        assertThat(filterAttributeMetadata).hasSize(29);
        verify(httpClient, never()).execute(argThat(new GraphqlQueryMatcher("attributesList")), any(ResponseHandler.class));

        // Range type
        FilterAttributeMetadata price = filterAttributeMetadata.stream().filter(f -> f.getAttributeCode().equals("price")).findFirst()
            .get();
        assertThat(price.getFilterInputType()).isEqualTo("FilterRangeTypeInput");
        assertThat(price.getAttributeType()).isEqualTo("Float");
        assertThat(price.getAttributeInputType()).isEqualTo("price");

        // Equal type for string
        FilterAttributeMetadata material = filterAttributeMetadata.stream().filter(f -> f.getAttributeCode().equals("material")).findFirst()
            .get();
        assertThat(material.getFilterInputType()).isEqualTo("FilterEqualTypeInput");
        assertThat(material.getAttributeType()).isEqualTo("String");
        assertThat(material.getAttributeInputType()).isEqualTo("multiselect");

        // Equal type for int/boolean
        FilterAttributeMetadata newAttr = filterAttributeMetadata.stream().filter(f -> f.getAttributeCode().equals("new")).findFirst()
            .get();
        assertThat(newAttr.getFilterInputType()).isEqualTo("FilterEqualTypeInput");
        assertThat(newAttr.getAttributeType()).isEqualTo("Int");
        assertThat(newAttr.getAttributeInputType()).isEqualTo("boolean");
    }

    @Test
    public void testRetrieveMetadataEnforcedPost() throws IOException {
        context.registerAdapter(Resource.class, GraphqlClient.class, (Function<Resource, GraphqlClient>) input -> input.getValueMap().get(
            "cq:graphqlClient") != null ? graphqlClient : null);

        MockOsgi.deactivate(searchFilterServiceUnderTest, context.bundleContext());
        MockOsgi.activate(searchFilterServiceUnderTest, context.bundleContext(), "enforcePost", Boolean.TRUE);

        final List<FilterAttributeMetadata> filterAttributeMetadata = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFilters(page);

        assertThat(filterAttributeMetadata).hasSize(29);

        verify(httpClient).execute(argThat(new GraphqlQueryMatcher("{__type", "GET")), any(ResponseHandler.class));
        verify(httpClient).execute(argThat(new GraphqlQueryMatcher("{customAttributeMetadata", "post")), any(ResponseHandler.class));
    }

    @Test
    public void testFilterQueriesReturnNull() {
        // We want to make sure that components will not fail if the __type and/or customAttributeMetadata fields are null
        // For example, 3rd-party integrations might not support this immediately

        GraphqlClient graphqlClient = Mockito.mock(GraphqlClient.class);
        context.registerAdapter(Resource.class, GraphqlClient.class, (Function<Resource, GraphqlClient>) input -> input.getValueMap().get(
            "cq:graphqlClient") != null ? graphqlClient : null);

        Query query = new Query();
        GraphqlResponse<Object, Object> response = new GraphqlResponse<Object, Object>();
        response.setData(query);
        when(graphqlClient.execute(any(), any(), any(), any())).thenReturn(response);

        final List<FilterAttributeMetadata> filterAttributeMetadata = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFilters(page);
        assertThat(filterAttributeMetadata).hasSize(0);
        verify(graphqlClient).execute(any(), any(), any(), any());
    }

    @Test
    public void testNullMagentoClient() {
        context.registerAdapter(Resource.class, GraphqlClient.class, (GraphqlClient) null);

        final List<FilterAttributeMetadata> filterAttributeMetadata = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFilters(page);

        assertThat(filterAttributeMetadata).isEmpty();
    }

    @Test
    public void testGraphqlResponsesWithErrors() {
        GraphqlClient graphqlClient = Mockito.mock(GraphqlClient.class);
        context.registerAdapter(Resource.class, GraphqlClient.class, (Function<Resource, GraphqlClient>) input -> input.getValueMap().get(
            "cq:graphqlClient") != null ? graphqlClient : null);

        Query query = new Query();
        GraphqlResponse<Object, Object> response = new GraphqlResponse<Object, Object>();
        response.setData(query);
        Error error = new Error();
        response.setErrors(Collections.singletonList(error));
        when(graphqlClient.execute(any(), any(), any(), any())).thenReturn(response);

        final List<FilterAttributeMetadata> filterAttributeMetadata = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFilters(page);
        assertThat(filterAttributeMetadata).hasSize(0);
    }

    @Test
    public void testRetrieveCurrentlyAvailableCommerceFiltersInfoWithErrors() {
        GraphqlClient graphqlClient = Mockito.mock(GraphqlClient.class);
        context.registerAdapter(Resource.class, GraphqlClient.class, (Function<Resource, GraphqlClient>) input -> input.getValueMap().get(
            "cq:graphqlClient") != null ? graphqlClient : null);

        Query query = new Query();
        GraphqlResponse<Object, Object> response = new GraphqlResponse<Object, Object>();
        response.setData(query);
        Error error = new Error();
        response.setErrors(Collections.singletonList(error));
        when(graphqlClient.execute(any(), any(), any(), any())).thenReturn(response);

        SlingHttpServletRequest request = context.request();

        final Pair<List<FilterAttributeMetadata>, List<Error>> filterAttributeMetadata = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFiltersInfo(request, page);
        assertThat(filterAttributeMetadata.getLeft()).hasSize(0);
        assertThat(filterAttributeMetadata.getRight()).containsExactly(error);
        verify(graphqlClient).execute(any(), any(), any(), any());
        assertResponseErrorsLoggedAtDebug(1);
    }

    @Test
    public void testEmptyFiltersSkipMetadataEvenWithEnforcedPost() {
        GraphqlClient graphqlClient = Mockito.mock(GraphqlClient.class);
        context.registerAdapter(Resource.class, GraphqlClient.class, graphqlClient);
        MockOsgi.deactivate(searchFilterServiceUnderTest, context.bundleContext());
        MockOsgi.activate(searchFilterServiceUnderTest, context.bundleContext(), "enforcePost", Boolean.TRUE);
        Query data = Mockito.mock(Query.class);
        __Type type = Mockito.mock(__Type.class);
        when(data.__getType()).thenReturn(type);
        when(type.getInputFields()).thenReturn(Collections.emptyList());
        GraphqlResponse<Object, Object> response = new GraphqlResponse<>();
        response.setData(data);
        when(graphqlClient.execute(any(), any(), any(), any())).thenReturn(response);

        Pair<List<FilterAttributeMetadata>, List<Error>> result = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFiltersInfo(context.request(), page);

        assertThat(result.getLeft()).isEmpty();
        assertThat(result.getRight()).isEmpty();
        verify(graphqlClient).execute(any(), any(), any(), any());
        assertResponseErrorsLoggedAtDebug(0);
    }

    @Test
    public void testMetadataErrorsLoggedAtDebug() {
        GraphqlClient graphqlClient = Mockito.mock(GraphqlClient.class);
        context.registerAdapter(Resource.class, GraphqlClient.class, graphqlClient);
        Query data = Mockito.mock(Query.class);
        __Type type = Mockito.mock(__Type.class);
        __InputValue filter = Mockito.mock(__InputValue.class);
        when(data.__getType()).thenReturn(type);
        when(type.getInputFields()).thenReturn(Collections.singletonList(filter));
        when(filter.getName()).thenReturn("color");
        when(filter.getType()).thenReturn(type);
        when(type.getName()).thenReturn("FilterEqualTypeInput");
        GraphqlResponse<Query, Error> introspection = new GraphqlResponse<>();
        introspection.setData(data);
        GraphqlResponse<Query, Error> metadata = new GraphqlResponse<>();
        Error error = new Error();
        error.setMessage("Metadata unavailable");
        error.setCategory("graphql-input");
        metadata.setErrors(Collections.singletonList(error));
        when(graphqlClient.<Query, Error>execute(any(), Mockito.eq(Query.class), Mockito.eq(Error.class), any()))
            .thenReturn(introspection, metadata);

        Pair<List<FilterAttributeMetadata>, List<Error>> result = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFiltersInfo(context.request(), page);

        assertThat(result.getRight()).containsExactly(error);
        verify(graphqlClient, Mockito.times(2)).execute(any(), any(), any(), any());
        assertResponseErrorsLoggedAtDebug(1);
    }

    @Test
    public void testIntrospectionNotAllowedUsesAttributesList() throws IOException {
        registerRealGraphqlClient();
        Utils.setupHttpResponse("graphql/magento-graphql-introspection-not-allowed.json", httpClient, HttpStatus.SC_OK, "{__type");
        Utils.setupHttpResponse("graphql/magento-graphql-attributes-list-result.json", httpClient, HttpStatus.SC_OK,
            "{attributesList_custom_");

        Pair<List<FilterAttributeMetadata>, List<Error>> result = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFiltersInfo(context.request(), page);

        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("color", EQUAL);
        expected.put("material", EQUAL);
        expected.put("name", MATCH);
        expected.put("description", MATCH);
        expected.put("price", RANGE);
        expected.put("news_from_date", RANGE);
        expected.put("special_from_date", RANGE);
        expected.put("new", EQUAL);
        expected.put("weight", MATCH);
        expected.putAll(STATIC_FILTERS);
        assertThat(toFilterTypes(result.getLeft())).isEqualTo(expected);
        assertThat(result.getRight()).isEmpty();

        // the attribute metadata is still fetched and merged for the fallback filters
        FilterAttributeMetadata price = result.getLeft().stream().filter(f -> f.getAttributeCode().equals("price")).findFirst().get();
        assertThat(price.getAttributeType()).isEqualTo("Float");
        assertThat(price.getAttributeInputType()).isEqualTo("price");

        verify(httpClient).execute(argThat(new GraphqlQueryMatcher(
            "{attributesList_custom_:attributesList(entityType:CATALOG_PRODUCT){items{code frontend_input options{value} "
                + "...on CatalogAttributeMetadata{is_filterable is_searchable is_visible_in_advanced_search}}}}", "GET")),
            any(ResponseHandler.class));
        verify(httpClient).execute(argThat(new GraphqlQueryMatcher("{customAttributeMetadata", "GET")), any(ResponseHandler.class));
        assertWarnLogged("the search filters were built from the product attributes list");
    }

    @Test
    public void testIntrospectionNotAllowedEnforcedPost() throws IOException {
        registerRealGraphqlClient();
        MockOsgi.deactivate(searchFilterServiceUnderTest, context.bundleContext());
        MockOsgi.activate(searchFilterServiceUnderTest, context.bundleContext(), "enforcePost", Boolean.TRUE);
        Utils.setupHttpResponse("graphql/magento-graphql-introspection-not-allowed.json", httpClient, HttpStatus.SC_OK, "{__type");
        Utils.setupHttpResponse("graphql/magento-graphql-attributes-list-result.json", httpClient, HttpStatus.SC_OK,
            "{attributesList_custom_");

        List<FilterAttributeMetadata> filters = searchFilterServiceUnderTest.retrieveCurrentlyAvailableCommerceFilters(page);

        assertThat(filters).hasSize(14);
        verify(httpClient).execute(argThat(new GraphqlQueryMatcher("{__type", "GET")), any(ResponseHandler.class));
        verify(httpClient).execute(argThat(new GraphqlQueryMatcher("{attributesList_custom_", "POST")), any(ResponseHandler.class));
        verify(httpClient).execute(argThat(new GraphqlQueryMatcher("{customAttributeMetadata", "POST")), any(ResponseHandler.class));
    }

    @Test
    public void testAttributesListUnknownFieldReturnsStaticFilters() throws IOException {
        // Adobe Commerce before 2.4.7 does not have the attributesList field
        registerRealGraphqlClient();
        Utils.setupHttpResponse("graphql/magento-graphql-introspection-not-allowed.json", httpClient, HttpStatus.SC_OK, "{__type");
        Utils.setupHttpResponse("graphql/magento-graphql-attributes-list-unknown-field.json", httpClient, HttpStatus.SC_OK,
            "{attributesList_custom_");

        Pair<List<FilterAttributeMetadata>, List<Error>> result = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFiltersInfo(context.request(), page);

        assertThat(toFilterTypes(result.getLeft())).isEqualTo(STATIC_FILTERS);
        assertThat(result.getRight()).isEmpty();
        assertWarnLogged("Cannot query field \"attributesList\" on type \"Query\".");
    }

    @Test
    public void testAttributesListHttpErrorReturnsStaticFilters() throws IOException {
        registerRealGraphqlClient();
        Utils.setupHttpResponse("graphql/magento-graphql-introspection-not-allowed.json", httpClient, HttpStatus.SC_OK, "{__type");
        Utils.setupHttpErrorResponse(httpClient, HttpStatus.SC_SERVICE_UNAVAILABLE, "{attributesList_custom_");

        Pair<List<FilterAttributeMetadata>, List<Error>> result = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFiltersInfo(context.request(), page);

        assertThat(toFilterTypes(result.getLeft())).isEqualTo(STATIC_FILTERS);
        assertThat(result.getRight()).isEmpty();
        assertWarnLogged("only the static search filters");
    }

    @Test
    public void testAttributesListAliasRefusedReturnsStaticFilters() {
        mockGraphqlClient(errorResponse(INTROSPECTION_NOT_ALLOWED), errorResponse("Field aliases are not allowed"));

        Pair<List<FilterAttributeMetadata>, List<Error>> result = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFiltersInfo(context.request(), page);

        assertThat(toFilterTypes(result.getLeft())).isEqualTo(STATIC_FILTERS);
        assertThat(result.getRight()).isEmpty();
        assertWarnLogged("Field aliases are not allowed");
    }

    @Test
    public void testAttributesListNullReturnsStaticFilters() {
        mockGraphqlClient(errorResponse(INTROSPECTION_NOT_ALLOWED), response("{\"data\":{\"attributesList_custom_\":null}}"));

        Pair<List<FilterAttributeMetadata>, List<Error>> result = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFiltersInfo(context.request(), page);

        assertThat(toFilterTypes(result.getLeft())).isEqualTo(STATIC_FILTERS);
        assertThat(result.getRight()).isEmpty();
        assertWarnLogged("no attributes returned");
    }

    @Test
    public void testFallbackWarningLoggedOncePerOutcome() {
        String attributesListJson = "{\"data\":{\"attributesList_custom_\":{\"items\":[{\"code\":\"color\",\"frontend_input\":"
            + "\"SELECT\",\"options\":[{\"value\":\"49\"}],\"is_filterable\":true}]}}}";
        mockGraphqlClient(errorResponse(INTROSPECTION_NOT_ALLOWED), Arrays.asList(response(attributesListJson),
            response(attributesListJson), errorResponse("service unavailable"), errorResponse("service unavailable"),
            response(attributesListJson)));
        String builtMessage = "the search filters were built from the product attributes list";
        String staticMessage = "only the static search filters";

        for (int i = 0; i < 5; i++) {
            searchFilterServiceUnderTest.retrieveCurrentlyAvailableCommerceFilters(page);
        }

        // each outcome is logged once as warning, its repetitions at debug level
        assertThat(countLogged(Level.WARN, builtMessage)).isEqualTo(1);
        assertThat(countLogged(Level.DEBUG, builtMessage)).isEqualTo(2);
        assertThat(countLogged(Level.WARN, staticMessage)).isEqualTo(1);
        assertThat(countLogged(Level.DEBUG, staticMessage)).isEqualTo(1);
        assertThat(appender.list.stream().filter(event -> event.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage))
            .allMatch(message -> message.endsWith("(repeated occurrences are logged at DEBUG level)"));
    }

    @Test
    public void testAttributesListWithoutItemsReturnsStaticFilters() {
        mockGraphqlClient(errorResponse(INTROSPECTION_NOT_ALLOWED), response("{\"data\":{\"attributesList_custom_\":{\"items\":null}}}"));

        Pair<List<FilterAttributeMetadata>, List<Error>> result = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFiltersInfo(context.request(), page);

        assertThat(toFilterTypes(result.getLeft())).isEqualTo(STATIC_FILTERS);
        assertThat(result.getRight()).isEmpty();
    }

    @Test
    public void testAttributesListWithoutDataReturnsStaticFilters() {
        mockGraphqlClient(errorResponse(INTROSPECTION_NOT_ALLOWED), new GraphqlResponse<>());

        Pair<List<FilterAttributeMetadata>, List<Error>> result = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFiltersInfo(context.request(), page);

        assertThat(toFilterTypes(result.getLeft())).isEqualTo(STATIC_FILTERS);
        assertThat(result.getRight()).isEmpty();
    }

    @Test
    public void testAttributesListReadThroughCustomAlias() {
        GraphqlResponse<Query, Error> attributesList = response("{\"data\":{\"attributesList_custom_\":{\"items\":["
            + "{\"code\":\"color\",\"frontend_input\":\"select\",\"options\":[{\"value\":\"1\"}],\"is_filterable\":true},"
            + "{\"code\":\"fabric\",\"is_searchable\":true,\"is_visible_in_advanced_search\":true},"
            + "{\"code\":\"brand\",\"frontend_input\":\"SELECT\",\"is_filterable\":true},"
            + "{\"code\":\"is_sale\",\"frontend_input\":\"BOOLEAN\",\"is_filterable\":\"true\"},"
            + "\"invalid\"]}}}");
        // the deserializer strips the _custom_ suffix and keeps the raw JSON
        assertThat(attributesList.getData().get("attributesList")).isNotNull();
        mockGraphqlClient(errorResponse(INTROSPECTION_NOT_ALLOWED), attributesList);

        Pair<List<FilterAttributeMetadata>, List<Error>> result = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFiltersInfo(context.request(), page);

        Map<String, String> expected = new LinkedHashMap<>();
        // lower case frontend_input is mapped as well
        expected.put("color", EQUAL);
        // without frontend_input the attribute is a match filter
        expected.put("fabric", MATCH);
        expected.putAll(STATIC_FILTERS);
        assertThat(toFilterTypes(result.getLeft())).isEqualTo(expected);
        assertThat(result.getRight()).isEmpty();
    }

    @Test
    public void testIntrospectionNotAllowedAmongOtherErrors() {
        Error other = new Error();
        other.setMessage("Some other error");
        Error introspection = new Error();
        introspection.setMessage("GraphQL INTROSPECTION IS NOT ALLOWED, but the query contained __schema or __type");
        GraphqlResponse<Query, Error> typeResponse = new GraphqlResponse<>();
        typeResponse.setErrors(Arrays.asList(other, introspection));
        mockGraphqlClient(typeResponse, errorResponse("Cannot query field \"attributesList\" on type \"Query\"."));

        Pair<List<FilterAttributeMetadata>, List<Error>> result = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFiltersInfo(context.request(), page);

        assertThat(toFilterTypes(result.getLeft())).isEqualTo(STATIC_FILTERS);
        assertThat(result.getRight()).isEmpty();
    }

    @Test
    public void testOtherIntrospectionErrorDoesNotUseAttributesList() {
        Error error = new Error();
        error.setMessage("The current customer isn't authorized.");
        GraphqlResponse<Query, Error> typeResponse = new GraphqlResponse<>();
        typeResponse.setErrors(Collections.singletonList(error));
        GraphqlClient graphqlClient = mockGraphqlClient(typeResponse, errorResponse("unexpected"));

        Pair<List<FilterAttributeMetadata>, List<Error>> result = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFiltersInfo(context.request(), page);

        assertThat(result.getLeft()).isEmpty();
        assertThat(result.getRight()).containsExactly(error);
        verify(graphqlClient, Mockito.times(1)).execute(any(), any(), any(), any());
        assertThat(appender.list.stream().filter(event -> event.getLevel() == Level.WARN).count()).isZero();
    }

    private void registerRealGraphqlClient() {
        context.registerAdapter(Resource.class, GraphqlClient.class, (Function<Resource, GraphqlClient>) input -> input.getValueMap().get(
            "cq:graphqlClient") != null ? graphqlClient : null);
    }

    /**
     * Registers a mocked GraphqlClient that returns the given responses for the __type and attributesList queries, and an empty
     * response for any other query.
     */
    private GraphqlClient mockGraphqlClient(GraphqlResponse<Query, Error> typeResponse,
        GraphqlResponse<Query, Error> attributesListResponse) {
        return mockGraphqlClient(typeResponse, Collections.singletonList(attributesListResponse));
    }

    /**
     * Same as {@link #mockGraphqlClient(GraphqlResponse, GraphqlResponse)} but returns the given attributesList responses in
     * order, the last one is repeated.
     */
    private GraphqlClient mockGraphqlClient(GraphqlResponse<Query, Error> typeResponse,
        List<GraphqlResponse<Query, Error>> attributesListResponses) {
        GraphqlClient client = Mockito.mock(GraphqlClient.class);
        context.registerAdapter(Resource.class, GraphqlClient.class, client);
        AtomicInteger attributesListCalls = new AtomicInteger();
        when(client.execute(any(), any(), any(), any())).thenAnswer(invocation -> {
            String query = invocation.getArgumentAt(0, GraphqlRequest.class).getQuery();
            if (query.startsWith("{__type")) {
                return typeResponse;
            }
            if (query.startsWith("{attributesList_custom_:attributesList(")) {
                int index = Math.min(attributesListCalls.getAndIncrement(), attributesListResponses.size() - 1);
                return attributesListResponses.get(index);
            }
            GraphqlResponse<Query, Error> empty = new GraphqlResponse<>();
            empty.setData(new Query());
            return empty;
        });
        return client;
    }

    private static GraphqlResponse<Query, Error> errorResponse(String message) {
        Error error = new Error();
        error.setMessage(message);
        error.setCategory("graphql");
        GraphqlResponse<Query, Error> response = new GraphqlResponse<>();
        response.setErrors(Collections.singletonList(error));
        return response;
    }

    private static GraphqlResponse<Query, Error> response(String json) {
        Type type = TypeToken.getParameterized(GraphqlResponse.class, Query.class, Error.class).getType();
        return QueryDeserializer.getGson().fromJson(json, type);
    }

    private static Map<String, String> toFilterTypes(List<FilterAttributeMetadata> filters) {
        return filters.stream().collect(Collectors.toMap(FilterAttributeMetadata::getAttributeCode,
            FilterAttributeMetadata::getFilterInputType, (a, b) -> a, LinkedHashMap::new));
    }

    private long countLogged(Level level, String messagePart) {
        return appender.list.stream().filter(event -> event.getLevel() == level && event.getFormattedMessage().contains(messagePart))
            .count();
    }

    private void assertWarnLogged(String messagePart) {
        assertThat(appender.list.stream().filter(event -> event.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage)
            .collect(Collectors.toList()))
                .hasSize(1)
                .allMatch(message -> message.contains(messagePart));
    }

    private void assertResponseErrorsLoggedAtDebug(long count) {
        assertThat(appender.list.stream().filter(event -> event.getLevel() == Level.ERROR).count()).isZero();
        assertThat(appender.list.stream()
            .filter(event -> event.getLevel() == Level.DEBUG && event.getFormattedMessage().startsWith("An error has occurred: "))
            .count()).isEqualTo(count);
    }
}
