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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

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
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.runners.MockitoJUnitRunner;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.adobe.cq.commerce.core.MockHttpClientBuilderFactory;
import com.adobe.cq.commerce.core.components.client.MagentoGraphqlClient;
import com.adobe.cq.commerce.core.components.services.ComponentsConfiguration;
import com.adobe.cq.commerce.core.search.models.FilterAttributeMetadata;
import com.adobe.cq.commerce.core.testing.GraphqlQueryMatcher;
import com.adobe.cq.commerce.core.testing.Utils;
import com.adobe.cq.commerce.graphql.client.GraphqlClient;
import com.adobe.cq.commerce.graphql.client.GraphqlRequest;
import com.adobe.cq.commerce.graphql.client.GraphqlResponse;
import com.adobe.cq.commerce.graphql.client.HttpMethod;
import com.adobe.cq.commerce.graphql.client.RequestOptions;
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
import static org.assertj.core.api.Assertions.entry;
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
    private static final Map<String, String> FIXED_FILTERS = ImmutableMap.of("category_uid", EQUAL, "category_id", EQUAL, "url_key",
        EQUAL, "sku", EQUAL);
    static final String PROBE_QUERY_START = "{products(filter:{\n";
    // the input fields of the filter types of Adobe Commerce
    private static final Map<String, List<String>> FILTER_TYPE_FIELDS = ImmutableMap.of(EQUAL, Arrays.asList("eq", "in"), MATCH,
        Arrays.asList("match", "match_type"), RANGE, Arrays.asList("from", "to"));
    // manufacturer_code is a text attribute configured as exact match attribute in Adobe Commerce
    private static final Map<String, String> PROBED_FILTERS = ImmutableMap.of("color", EQUAL, "description", MATCH,
        "manufacturer_code", EQUAL, "price", RANGE);
    private static final List<String> PROBED_CODES = Arrays.asList("utm_source", "price", "colr", "manufacturer_code", "color",
        "description");
    private static final String PROBED_METADATA = "{\"data\":{\"customAttributeMetadata\":{\"items\":["
        + "{\"attribute_code\":\"color\",\"input_type\":\"select\"},"
        + "{\"attribute_code\":\"description\",\"input_type\":\"textarea\"},"
        + "{\"attribute_code\":\"manufacturer_code\",\"input_type\":\"text\"},"
        + "{\"attribute_code\":\"price\",\"input_type\":\"price\"}]}}}";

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
    public void testRetrieveMetadata() {
        context.registerAdapter(Resource.class, GraphqlClient.class, (Function<Resource, GraphqlClient>) input -> input.getValueMap().get(
            "cq:graphqlClient") != null ? graphqlClient : null);

        final List<FilterAttributeMetadata> filterAttributeMetadata = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFilters(page);

        assertThat(filterAttributeMetadata).hasSize(29);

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

        final SearchFilterServiceImpl.AvailableFilters filterAttributeMetadata = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFiltersInfo(request, page);
        assertThat(filterAttributeMetadata.getFilters()).hasSize(0);
        assertThat(filterAttributeMetadata.getErrors()).containsExactly(error);
        assertThat(filterAttributeMetadata.isIntrospectionDisabled()).isFalse();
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

        SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFiltersInfo(context.request(), page);

        assertThat(result.getFilters()).isEmpty();
        assertThat(result.getErrors()).isEmpty();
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

        SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFiltersInfo(context.request(), page);

        assertThat(result.getErrors()).containsExactly(error);
        verify(graphqlClient, Mockito.times(2)).execute(any(), any(), any(), any());
        assertResponseErrorsLoggedAtDebug(1);
    }

    @Test
    public void testIntrospectionNotAllowedReturnsFixedFilters() {
        GraphqlClient graphqlClient = mockGraphqlClient(errorResponse(INTROSPECTION_NOT_ALLOWED), errorResponse("unexpected"));

        SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFiltersInfo(context.request(), page);

        assertThat(toFilterTypes(result.getFilters())).isEqualTo(FIXED_FILTERS);
        assertThat(result.getErrors()).isEmpty();
        assertThat(result.isIntrospectionDisabled()).isTrue();
        // no attribute metadata is fetched for the fixed filters
        verify(graphqlClient, Mockito.times(1)).execute(any(), any(), any(), any());
        assertWarnLogged("GraphQL introspection is not allowed, the search filters are resolved from the validation errors of probe "
            + "queries");
    }

    @Test
    public void testIntrospectionNotAllowedWarningLoggedOnce() {
        mockGraphqlClient(errorResponse(INTROSPECTION_NOT_ALLOWED), errorResponse("unexpected"));
        String message = "the search filters are resolved from the validation errors of probe queries";

        for (int i = 0; i < 3; i++) {
            assertThat(searchFilterServiceUnderTest.retrieveCurrentlyAvailableCommerceFilters(page)).hasSize(FIXED_FILTERS.size());
        }

        assertThat(countLogged(Level.WARN, message)).isEqualTo(1);
        assertThat(countLogged(Level.DEBUG, message)).isEqualTo(2);
        assertThat(appender.list.stream().filter(event -> event.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage))
            .allMatch(m -> m.endsWith("(repeated occurrences are logged at DEBUG level)"));
    }

    @Test
    public void testIntrospectionNotAllowedAmongOtherErrors() {
        Error other = new Error();
        other.setMessage("Some other error");
        Error introspection = new Error();
        introspection.setMessage("GraphQL INTROSPECTION IS NOT ALLOWED, but the query contained __schema or __type");
        GraphqlResponse<Query, Error> typeResponse = new GraphqlResponse<>();
        typeResponse.setErrors(Arrays.asList(other, introspection));
        mockGraphqlClient(typeResponse, errorResponse("unexpected"));

        SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFiltersInfo(context.request(), page);

        assertThat(toFilterTypes(result.getFilters())).isEqualTo(FIXED_FILTERS);
        assertThat(result.getErrors()).isEmpty();
        assertThat(result.isIntrospectionDisabled()).isTrue();
    }

    @Test
    public void testOtherIntrospectionErrorKeepsErrors() {
        Error error = new Error();
        error.setMessage("The current customer isn't authorized.");
        GraphqlResponse<Query, Error> typeResponse = new GraphqlResponse<>();
        typeResponse.setErrors(Collections.singletonList(error));
        GraphqlClient graphqlClient = mockGraphqlClient(typeResponse, errorResponse("unexpected"));

        SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest
            .retrieveCurrentlyAvailableCommerceFiltersInfo(context.request(), page);

        assertThat(result.getFilters()).isEmpty();
        assertThat(result.getErrors()).containsExactly(error);
        assertThat(result.isIntrospectionDisabled()).isFalse();
        verify(graphqlClient, Mockito.times(1)).execute(any(), any(), any(), any());
        assertThat(appender.list.stream().filter(event -> event.getLevel() == Level.WARN).count()).isZero();
    }

    @Test
    public void testRetrieveAttributeFilters() {
        GraphqlResponse<Query, Error> metadata = response("{\"data\":{\"customAttributeMetadata\":{\"items\":["
            + "{\"attribute_code\":\"color\",\"attribute_type\":\"Int\",\"input_type\":\"select\"},"
            + "{\"attribute_code\":\"new\",\"attribute_type\":\"Int\",\"input_type\":\"boolean\"},"
            + "{\"attribute_code\":\"price\",\"attribute_type\":\"Float\",\"input_type\":\"price\"},"
            + "{\"attribute_code\":\"news_from_date\",\"attribute_type\":\"String\",\"input_type\":\"date\"},"
            + "{\"attribute_code\":\"description\",\"attribute_type\":\"String\",\"input_type\":\"textarea\"},"
            + "{\"attribute_code\":\"manufacturer_code\",\"attribute_type\":\"String\",\"input_type\":\"text\"},"
            + "{\"attribute_code\":\"sku\",\"attribute_type\":\"String\",\"input_type\":\"text\"},"
            + "{\"input_type\":\"select\"},"
            + "null]}},\"errors\":[{\"message\":\"The attribute with a \\\"category_url_path\\\" attributeCode doesn't exist.\"}]}");
        Map<String, String> filterFields = ImmutableMap.<String, String>builder().put("category_uid", EQUAL)
            .put("category_url_path", EQUAL).put("color", EQUAL)
            .put("description", MATCH).put("manufacturer_code", EQUAL).put("name", MATCH).put("new", EQUAL).put("news_from_date",
                RANGE).put("price", RANGE).put("sku", EQUAL).build();
        List<String> probes = new ArrayList<>();
        GraphqlClient graphqlClient = mockGraphqlClient(errorResponse("unexpected"), Collections.singletonList(metadata),
            commerceProbe(filterFields, false, true, probes));

        SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest.retrieveAttributeFilters(context.request(),
            page, Arrays.asList("utm_source", "price", "color", "new", "news_from_date", "description", "category_url_path", "colr",
                null, "foo-bar", "cif_filter_type_probe", "color", "manufacturer_code", "sku", "category_uid"));

        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("category_uid", EQUAL);
        expected.put("category_url_path", EQUAL);
        expected.put("color", EQUAL);
        expected.put("description", MATCH);
        expected.put("manufacturer_code", EQUAL);
        expected.put("new", EQUAL);
        expected.put("news_from_date", RANGE);
        expected.put("price", RANGE);
        expected.put("sku", EQUAL);
        assertThat(toFilterTypes(result.getFilters())).isEqualTo(expected);
        assertThat(result.getErrors()).isEmpty();
        assertThat(result.isIntrospectionDisabled()).isTrue();
        FilterAttributeMetadata newAttr = result.getFilters().stream().filter(f -> f.getAttributeCode().equals("new")).findFirst()
            .get();
        assertThat(newAttr.getAttributeType()).isEqualTo("Int");
        assertThat(newAttr.getAttributeInputType()).isEqualTo("boolean");
        // a filter field that is not a product attribute has no metadata
        FilterAttributeMetadata categoryUrlPath = result.getFilters().stream()
            .filter(f -> f.getAttributeCode().equals("category_url_path")).findFirst().get();
        assertThat(categoryUrlPath.getAttributeInputType()).isNull();

        // the metadata of all GraphQL names is fetched first, sorted to get the same query for the same codes
        ArgumentCaptor<GraphqlRequest> request = ArgumentCaptor.forClass(GraphqlRequest.class);
        ArgumentCaptor<RequestOptions> options = ArgumentCaptor.forClass(RequestOptions.class);
        verify(graphqlClient, Mockito.times(2)).execute(request.capture(), any(), any(), options.capture());
        assertThat(request.getAllValues().get(0).getQuery())
            .startsWith("{customAttributeMetadata(attributes:[{attribute_code:\"category_uid\",")
            .contains("{attribute_code:\"colr\",")
            .contains("{attribute_code:\"utm_source\",entity_type:\"4\"}]")
            .doesNotContain("foo-bar")
            .doesNotContain("cif_filter_type_probe");
        // all errors are reported, the codes are probed in a single query with the filter types guessed from the metadata, the
        // product attributes and the fixed filter fields first
        assertThat(probes).containsExactly(PROBE_QUERY_START
            + "category_uid:{eq:\"\"}\n"
            + "color:{eq:\"\"}\n"
            + "description:{match:\"\"}\n"
            + "manufacturer_code:{match:\"\"}\n"
            + "new:{eq:\"\"}\n"
            + "news_from_date:{from:\"\"}\n"
            + "price:{from:\"\"}\n"
            + "sku:{eq:\"\"}\n"
            + "category_url_path:{eq:\"\"}\n"
            + "colr:{eq:\"\"}\n"
            + "utm_source:{eq:\"\"}\n"
            + "cif_filter_type_probe:{eq:\"\"}\n"
            + "}){total_count}}");
        // POST is not enforced, the default HTTP method of the client is used
        assertThat(options.getAllValues()).extracting(RequestOptions::getHttpMethod).containsOnly((HttpMethod) null);
        // the validation errors of the probe are expected and not logged, the metadata errors are logged at DEBUG level
        assertResponseErrorsLoggedAtDebug(1);
        assertThat(countLogged(Level.DEBUG, "could not be resolved")).isZero();
    }

    @Test
    public void testRetrieveAttributeFiltersFirstErrorOnly() {
        // Adobe Commerce 2.4.3-p2 and later report only the first validation error if not in developer mode
        List<String> probes = new ArrayList<>();
        mockGraphqlClient(errorResponse("unexpected"), Collections.singletonList(response(PROBED_METADATA)), commerceProbe(
            PROBED_FILTERS, true, true, true, probes));

        SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest.retrieveAttributeFilters(context.request(),
            page, PROBED_CODES);

        assertThat(toFilterTypes(result.getFilters())).isEqualTo(PROBED_FILTERS);
        assertThat(result.getErrors()).isEmpty();
        // the codes after the first error are probed again until the end of the probe query is reported
        assertThat(probes).containsExactly(
            PROBE_QUERY_START + "color:{eq:\"\"}\ndescription:{match:\"\"}\nmanufacturer_code:{match:\"\"}\nprice:{from:\"\"}\n"
                + "colr:{eq:\"\"}\nutm_source:{eq:\"\"}\ncif_filter_type_probe:{eq:\"\"}\n}){total_count}}",
            PROBE_QUERY_START + "price:{from:\"\"}\ncolr:{eq:\"\"}\nutm_source:{eq:\"\"}\ncif_filter_type_probe:{eq:\"\"}\n"
                + "}){total_count}}",
            PROBE_QUERY_START + "utm_source:{eq:\"\"}\ncif_filter_type_probe:{eq:\"\"}\n}){total_count}}");
        assertThat(countLogged(Level.DEBUG, "could not be resolved")).isZero();
    }

    @Test
    public void testRetrieveAttributeFiltersWithoutInputType() {
        // Adobe Commerce returns metadata without input type for codes that are not product attributes, like the filter field
        // category_url_path of Adobe Commerce 2.4.7 and later, or utm_source, which is no filter field, like category_url_path
        // before 2.4.7
        GraphqlResponse<Query, Error> metadata = response("{\"data\":{\"customAttributeMetadata\":{\"items\":["
            + "{\"attribute_code\":\"category_url_path\",\"attribute_type\":\"AnyType\",\"input_type\":null},"
            + "{\"attribute_code\":\"color\",\"attribute_type\":\"Int\",\"input_type\":\"select\"},"
            + "{\"attribute_code\":\"utm_source\",\"attribute_type\":\"AnyType\",\"input_type\":null}]}}}");
        Map<String, String> filterFields = ImmutableMap.of("category_url_path", EQUAL, "color", EQUAL);
        List<String> probes = new ArrayList<>();
        mockGraphqlClient(errorResponse("unexpected"), Collections.singletonList(metadata), commerceProbe(filterFields, true, true,
            true, probes));

        SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest.retrieveAttributeFilters(context.request(),
            page, Arrays.asList("utm_source", "color", "category_url_path"));

        assertThat(toFilterTypes(result.getFilters())).isEqualTo(filterFields);
        // the codes without input type are guessed to be equality filters and probed after the product attributes, category_url_path
        // before the other codes, then one probe resolves all codes
        assertThat(probes).containsExactly(
            PROBE_QUERY_START + "color:{eq:\"\"}\ncategory_url_path:{eq:\"\"}\nutm_source:{eq:\"\"}\ncif_filter_type_probe:{eq:\"\"}\n"
                + "}){total_count}}");
    }

    @Test
    public void testRetrieveAttributeFiltersWithManyOtherCodes() {
        // tracking parameters are no product attributes, but Adobe Commerce returns metadata without input type for them. More of
        // them than the maximum number of probe queries must not prevent resolving the filter fields that are sorted after them
        List<String> trackingCodes = Arrays.asList("_ga", "_gl", "dclid", "fbclid", "gbraid", "gclid", "igshid", "mc_cid", "mc_eid",
            "msclkid", "mkt_tok");
        StringBuilder items = new StringBuilder("{\"attribute_code\":\"price\",\"attribute_type\":\"Float\",\"input_type\":\"price\"}");
        trackingCodes.forEach(code -> items.append(",{\"attribute_code\":\"").append(code).append(
            "\",\"attribute_type\":\"AnyType\",\"input_type\":null}"));
        GraphqlResponse<Query, Error> metadata = response("{\"data\":{\"customAttributeMetadata\":{\"items\":[" + items + "]}}}");
        Map<String, String> filterFields = ImmutableMap.of("category_url_path", EQUAL, "category_uid", EQUAL, "price", RANGE);
        List<String> probes = new ArrayList<>();
        mockGraphqlClient(errorResponse("unexpected"), Collections.singletonList(metadata), commerceProbe(filterFields, true, true,
            true, probes));
        List<String> codes = new ArrayList<>(trackingCodes);
        codes.addAll(Arrays.asList("price", "category_url_path", "category_uid"));

        SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest.retrieveAttributeFilters(context.request(),
            page, codes);

        assertThat(toFilterTypes(result.getFilters())).isEqualTo(filterFields);
        assertThat(result.getErrors()).isEmpty();
        // the first probe query resolves the filter fields, each other code costs one probe query until the maximum is reached
        assertThat(probes).hasSize(10);
        assertThat(probes.get(0)).startsWith(PROBE_QUERY_START
            + "category_uid:{eq:\"\"}\nprice:{from:\"\"}\ncategory_url_path:{eq:\"\"}\n_ga:{eq:\"\"}\n");
        assertThat(countLogged(Level.DEBUG, "The filter types of [msclkid] could not be resolved")).isEqualTo(1);
    }

    @Test
    public void testRetrieveAttributeFiltersWithoutCategoryUrlPathFilter() {
        // category_url_path is no filter field before Adobe Commerce 2.4.7
        GraphqlResponse<Query, Error> metadata = response("{\"data\":{\"customAttributeMetadata\":{\"items\":["
            + "{\"attribute_code\":\"category_url_path\",\"attribute_type\":\"AnyType\",\"input_type\":null},"
            + "{\"attribute_code\":\"color\",\"attribute_type\":\"Int\",\"input_type\":\"select\"}]}}}");
        Map<String, String> filterFields = ImmutableMap.of("color", EQUAL);
        List<String> probes = new ArrayList<>();
        mockGraphqlClient(errorResponse("unexpected"), Collections.singletonList(metadata), commerceProbe(filterFields, true, true,
            true, probes));

        SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest.retrieveAttributeFilters(context.request(),
            page, Arrays.asList("category_url_path", "color"));

        assertThat(toFilterTypes(result.getFilters())).isEqualTo(filterFields);
        // category_url_path is probed last, its error resolves all codes
        assertThat(probes).hasSize(1);
    }

    @Test
    public void testRetrieveAttributeFiltersMaxProbeQueries() {
        MockOsgi.deactivate(searchFilterServiceUnderTest, context.bundleContext());
        // at least one probe query is executed
        MockOsgi.activate(searchFilterServiceUnderTest, context.bundleContext(), "maxProbeQueries", 0);
        List<String> probes = new ArrayList<>();
        mockGraphqlClient(errorResponse("unexpected"), Collections.singletonList(response(PROBED_METADATA)), commerceProbe(
            PROBED_FILTERS, true, true, true, probes));

        SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest.retrieveAttributeFilters(context.request(),
            page, PROBED_CODES);

        // the codes after the first error are ignored
        assertThat(toFilterTypes(result.getFilters())).isEqualTo(ImmutableMap.of("color", EQUAL, "description", MATCH,
            "manufacturer_code", EQUAL));
        assertThat(result.getErrors()).isEmpty();
        assertThat(probes).hasSize(1);
        assertThat(countLogged(Level.DEBUG, "The filter types of [price, colr, utm_source] could not be resolved")).isEqualTo(1);
        // reaching the limit is expected, e.g. for tracking parameters, it is not an error
        assertThat(countLogged(Level.ERROR, "")).isZero();
    }

    @Test
    public void testRetrieveAttributeFiltersWithQuotedTypes() {
        // newer graphql-php versions quote the type names in the validation errors, without metadata all codes are guessed to be
        // equality filters
        List<String> probes = new ArrayList<>();
        mockGraphqlClient(errorResponse("unexpected"), Collections.singletonList(errorResponse("unexpected")), commerceProbe(
            ImmutableMap.of("color", EQUAL, "name", MATCH), true, true, probes));

        SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest.retrieveAttributeFilters(context.request(),
            page, Arrays.asList("name", "color", "size"));

        assertThat(toFilterTypes(result.getFilters())).isEqualTo(ImmutableMap.of("color", EQUAL, "name", MATCH));
        assertThat(result.getErrors()).isEmpty();
        assertThat(probes).containsExactly(PROBE_QUERY_START + "color:{eq:\"\"}\nname:{eq:\"\"}\nsize:{eq:\"\"}\n"
            + "cif_filter_type_probe:{eq:\"\"}\n}){total_count}}");
    }

    @Test
    public void testRetrieveAttributeFiltersWithoutErrorLocations() {
        List<String> probes = new ArrayList<>();
        mockGraphqlClient(errorResponse("unexpected"), Collections.singletonList(errorResponse("unexpected")), commerceProbe(
            ImmutableMap.of("color", EQUAL, "price", RANGE), false, false, probes));

        SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest.retrieveAttributeFilters(context.request(),
            page, Arrays.asList("price", "color", "utm_source"));

        assertThat(toFilterTypes(result.getFilters())).isEqualTo(ImmutableMap.of("color", EQUAL, "price", RANGE));
        assertThat(result.getErrors()).isEmpty();
        // the filter type error cannot be assigned to a code, the codes are probed one by one, the code reported as unknown field
        // is not probed again
        assertThat(probes).hasSize(3);
        assertThat(probes.get(1)).isEqualTo(PROBE_QUERY_START + "color:{eq:\"\"}\ncif_filter_type_probe:{eq:\"\"}\n}){total_count}}");
        assertThat(probes.get(2)).isEqualTo(PROBE_QUERY_START + "price:{eq:\"\"}\ncif_filter_type_probe:{eq:\"\"}\n}){total_count}}");
    }

    @Test
    public void testRetrieveAttributeFiltersWithInvalidErrorLocations() {
        List<String> probes = new ArrayList<>();
        GraphqlResponse<Query, Error> invalidLocations = response("{\"errors\":["
            + "{\"message\":\"Field \\\"eq\\\" is not defined by type FilterMatchTypeInput.\","
            + "\"locations\":[{\"line\":1,\"column\":1}]},"
            + "{\"message\":\"Field \\\"eq\\\" is not defined by type FilterMatchTypeInput.\","
            + "\"locations\":[null,{\"column\":1},{\"line\":9,\"column\":1}]},"
            + "{\"message\":\"Field \\\"match\\\" is not defined by type FilterEqualTypeInput.\","
            + "\"locations\":[{\"line\":2,\"column\":7}]},"
            + "{\"message\":\"Field \\\"cif_filter_type_probe\\\" is not defined by type ProductAttributeFilterInput.\","
            + "\"locations\":[{\"line\":4,\"column\":1}]}]}");
        Function<String, GraphqlResponse<Query, Error>> commerce = commerceProbe(ImmutableMap.of("color", EQUAL, "size", EQUAL),
            false, true, probes);
        mockGraphqlClient(errorResponse("unexpected"), Collections.singletonList(errorResponse("unexpected")), query -> {
            if (probes.isEmpty()) {
                probes.add(query);
                return invalidLocations;
            }
            return commerce.apply(query);
        });

        SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest.retrieveAttributeFilters(context.request(),
            page, Arrays.asList("size", "color"));

        assertThat(toFilterTypes(result.getFilters())).isEqualTo(ImmutableMap.of("color", EQUAL, "size", EQUAL));
        // the locations do not point to a code probed with the reported field, the codes are probed one by one
        assertThat(probes).hasSize(3);
    }

    @Test
    public void testRetrieveAttributeFiltersWithErrors() {
        Error transportError = new Error();
        transportError.setMessage("Failed to send request");
        transportError.setCategory(MagentoGraphqlClient.RUNTIME_ERROR_CATEGORY);
        Error otherError = new Error();
        otherError.setMessage("Syntax Error: Unexpected <EOF>");
        Error otherField = new Error();
        otherField.setMessage("Field \"foo\" is not defined by type ProductAttributeFilterInput.");
        GraphqlResponse<Query, Error> probeResponse = new GraphqlResponse<>();
        probeResponse.setErrors(Arrays.asList(transportError, null, otherError, new Error(), otherField));
        GraphqlClient graphqlClient = mockGraphqlClient(errorResponse("unexpected"), Collections.singletonList(errorResponse(
            "unexpected")), query -> probeResponse);

        SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest.retrieveAttributeFilters(context.request(),
            page, Arrays.asList("color", "size"));

        assertThat(result.getFilters()).isEmpty();
        // only transport errors are returned, like the errors of the other queries
        assertThat(result.getErrors()).containsExactly(transportError);
        // the metadata query and a single probe, the probe is not repeated without progress
        verify(graphqlClient, Mockito.times(2)).execute(any(), any(), any(), any());
        assertResponseErrorsLoggedAtDebug(5);
        assertThat(countLogged(Level.DEBUG, "The filter types of [color, size] could not be resolved")).isEqualTo(1);
    }

    @Test
    public void testRetrieveAttributeFiltersWithProductFilterInput() {
        // before Adobe Commerce 2.3.4 the products filter is ProductFilterInput, its fields are of type FilterTypeInput, which has
        // the eq field, and the customAttributeMetadata items have no input_type
        Map<String, Object> unknownCode = ImmutableMap.of("message", "Field \"utm_source\" is not defined by type ProductFilterInput.",
            "locations", Collections.singletonList(ImmutableMap.of("line", 5, "column", 1)));
        Map<String, Object> unknownProbe = ImmutableMap.of("message",
            "Field \"cif_filter_type_probe\" is not defined by type ProductFilterInput.", "locations", Collections.singletonList(
                ImmutableMap.of("line", 6, "column", 1)));
        GraphqlResponse<Query, Error> probeResponse = response(QueryDeserializer.getGson().toJson(ImmutableMap.of("errors", Arrays
            .asList(unknownCode, unknownProbe))));
        List<String> probes = new ArrayList<>();
        mockGraphqlClient(errorResponse("unexpected"), Collections.singletonList(errorResponse(
            "Cannot query field \"input_type\" on type \"Attribute\".")), query -> {
                probes.add(query);
                return probeResponse;
            });

        SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest.retrieveAttributeFilters(context.request(),
            page, Arrays.asList("utm_source", "price", "name", "sku"));

        // ProductFilterInput is not supported, its fields are not reported as filters of an unknown type
        assertThat(result.getFilters()).isEmpty();
        assertThat(result.getErrors()).isEmpty();
        assertThat(probes).containsExactly(PROBE_QUERY_START + "sku:{eq:\"\"}\nname:{eq:\"\"}\nprice:{eq:\"\"}\nutm_source:{eq:\"\"}\n"
            + "cif_filter_type_probe:{eq:\"\"}\n}){total_count}}");
        assertThat(countLogged(Level.ERROR, "The filter types of [sku, name, price, utm_source] could not be resolved from the "
            + "GraphQL validation errors of the probe query, their search filters are missing. The products filter or the validation "
            + "error messages of this Adobe Commerce version may not be supported: Field \"utm_source\" is not defined by type "
            + "ProductFilterInput.")).isEqualTo(1);
    }

    @Test
    public void testRetrieveAttributeFiltersWithUnrecognizedProbeErrorsLogsErrorOnce() {
        // e.g. a future Adobe Commerce version that changes the validation error messages or ignores unknown filter fields
        List<GraphqlResponse<Query, Error>> probeResponses = Arrays.asList(
            errorResponse("Unknown field \"color\" in input type \"ProductAttributeFilterInput\".\r\nLine 2"),
            response("{\"data\":{\"products\":{\"total_count\":0}}}"));
        List<String> probes = new ArrayList<>();
        mockGraphqlClient(errorResponse("unexpected"), Collections.singletonList(errorResponse("unexpected")), query -> {
            probes.add(query);
            return probeResponses.get(probes.size() - 1);
        });

        for (List<String> codes : Arrays.asList(Arrays.asList("color", "size"), Collections.singletonList("material"))) {
            SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest.retrieveAttributeFilters(context.request(),
                page, codes);
            assertThat(result.getFilters()).isEmpty();
            assertThat(result.getErrors()).isEmpty();
        }

        // the probe is not repeated without progress
        assertThat(probes).hasSize(2);
        String message = "could not be resolved from the GraphQL validation errors of the probe query, their search filters are "
            + "missing. The products filter or the validation error messages of this Adobe Commerce version may not be supported: ";
        assertThat(appender.list.stream().filter(event -> event.getLevel() == Level.ERROR).map(ILoggingEvent::getFormattedMessage))
            .containsExactly("The filter types of [color, size] " + message + "Unknown field \"color\" in input type "
                + "\"ProductAttributeFilterInput\".  Line 2 (repeated occurrences are logged at DEBUG level)");
        assertThat(countLogged(Level.DEBUG, "The filter types of [material] " + message + "no GraphQL validation error was returned"))
            .isEqualTo(1);
    }

    @Test
    public void testRetrieveAttributeFiltersEnforcedPost() {
        MockOsgi.deactivate(searchFilterServiceUnderTest, context.bundleContext());
        MockOsgi.activate(searchFilterServiceUnderTest, context.bundleContext(), "enforcePost", Boolean.TRUE);
        Error metadataError = new Error();
        metadataError.setMessage("Failed to send request");
        metadataError.setCategory(MagentoGraphqlClient.RUNTIME_ERROR_CATEGORY);
        GraphqlResponse<Query, Error> metadata = response(
            "{\"data\":{\"customAttributeMetadata\":{\"items\":[{\"attribute_code\":\"color\",\"input_type\":\"select\"}]}}}");
        metadata.setErrors(Collections.singletonList(metadataError));
        GraphqlClient graphqlClient = mockGraphqlClient(errorResponse("unexpected"), Collections.singletonList(metadata),
            commerceProbe(ImmutableMap.of("color", EQUAL), false, true, new ArrayList<>()));

        SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest.retrieveAttributeFilters(context.request(),
            page, Collections.singletonList("color"));

        assertThat(toFilterTypes(result.getFilters())).containsOnly(entry("color", EQUAL));
        assertThat(result.getFilters().get(0).getAttributeInputType()).isEqualTo("select");
        assertThat(result.getErrors()).containsExactly(metadataError);
        ArgumentCaptor<RequestOptions> options = ArgumentCaptor.forClass(RequestOptions.class);
        verify(graphqlClient, Mockito.times(2)).execute(any(), any(), any(), options.capture());
        assertThat(options.getAllValues()).extracting(RequestOptions::getHttpMethod).containsOnly(HttpMethod.POST);
    }

    @Test
    public void testRetrieveAttributeFiltersWithoutMetadata() {
        GraphqlResponse<Query, Error> nullItems = response("{\"data\":{\"customAttributeMetadata\":{\"items\":null}}}");
        mockGraphqlClient(errorResponse("unexpected"), Arrays.asList(errorResponse("Internal server error"), nullItems, response(
            "{\"data\":{\"customAttributeMetadata\":null}}")), commerceProbe(ImmutableMap.of("color", EQUAL, "price", RANGE), false,
                true, new ArrayList<>()));
        Map<String, String> expected = ImmutableMap.of("color", EQUAL, "price", RANGE);

        for (int i = 0; i < 3; i++) {
            SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest.retrieveAttributeFilters(context.request(),
                page, Arrays.asList("price", "color"));
            assertThat(toFilterTypes(result.getFilters())).isEqualTo(expected);
            assertThat(result.getFilters()).extracting(FilterAttributeMetadata::getAttributeInputType).containsOnly((String) null);
            assertThat(result.getErrors()).isEmpty();
        }
    }

    @Test
    public void testRetrieveAttributeFiltersWithoutClient() {
        context.registerAdapter(Resource.class, GraphqlClient.class, (GraphqlClient) null);

        SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest.retrieveAttributeFilters(context.request(),
            page, Arrays.asList("price", "color"));

        assertThat(result.getFilters()).isEmpty();
        assertThat(result.getErrors()).isEmpty();
        assertThat(result.isIntrospectionDisabled()).isTrue();
    }

    @Test
    public void testRetrieveAttributeFiltersWithoutAttributes() {
        GraphqlClient graphqlClient = mockGraphqlClient(errorResponse("unexpected"), errorResponse("unexpected"));

        for (List<String> codes : Arrays.asList(Collections.<String>emptyList(), null, Arrays.asList(null, "foo-bar",
            "cif_filter_type_probe", "1st"))) {
            SearchFilterServiceImpl.AvailableFilters result = searchFilterServiceUnderTest.retrieveAttributeFilters(context.request(),
                page, codes);
            assertThat(result.getFilters()).isEmpty();
            assertThat(result.getErrors()).isEmpty();
        }
        verify(graphqlClient, never()).execute(any(), any(), any(), any());
    }

    /**
     * Registers a mocked GraphqlClient that returns the given responses for the __type and customAttributeMetadata queries.
     */
    private GraphqlClient mockGraphqlClient(GraphqlResponse<Query, Error> typeResponse,
        GraphqlResponse<Query, Error> metadataResponse) {
        return mockGraphqlClient(typeResponse, Collections.singletonList(metadataResponse));
    }

    /**
     * Same as {@link #mockGraphqlClient(GraphqlResponse, GraphqlResponse)} but returns the given customAttributeMetadata
     * responses in order, the last one is repeated.
     */
    private GraphqlClient mockGraphqlClient(GraphqlResponse<Query, Error> typeResponse,
        List<GraphqlResponse<Query, Error>> metadataResponses) {
        return mockGraphqlClient(typeResponse, metadataResponses, null);
    }

    /**
     * Same as {@link #mockGraphqlClient(GraphqlResponse, List)} but answers the probe queries of the filter types with the given
     * function.
     */
    private GraphqlClient mockGraphqlClient(GraphqlResponse<Query, Error> typeResponse,
        List<GraphqlResponse<Query, Error>> metadataResponses, Function<String, GraphqlResponse<Query, Error>> probe) {
        GraphqlClient client = Mockito.mock(GraphqlClient.class);
        context.registerAdapter(Resource.class, GraphqlClient.class, client);
        AtomicInteger metadataCalls = new AtomicInteger();
        when(client.execute(any(), any(), any(), any())).thenAnswer(invocation -> {
            String query = invocation.getArgumentAt(0, GraphqlRequest.class).getQuery();
            if (query.startsWith("{__type")) {
                return typeResponse;
            }
            if (query.startsWith("{customAttributeMetadata")) {
                int index = Math.min(metadataCalls.getAndIncrement(), metadataResponses.size() - 1);
                return metadataResponses.get(index);
            }
            if (probe != null && query.startsWith(PROBE_QUERY_START)) {
                return probe.apply(query);
            }
            throw new IllegalArgumentException("Unexpected query " + query);
        });
        return client;
    }

    /**
     * Answers the probe queries like the GraphQL validation of Adobe Commerce: each code that is not one of the given filter fields
     * is reported as unknown field of ProductAttributeFilterInput, for each filter field the probe field is reported as unknown
     * field of its filter type at the line of the code. The probe queries are added to the given list.
     */
    static Function<String, GraphqlResponse<Query, Error>> commerceProbe(Map<String, String> filterFields,
        boolean quotedTypes, boolean withLocations, List<String> probes) {
        return commerceProbe(filterFields, quotedTypes, withLocations, false, probes);
    }

    /**
     * Same as {@link #commerceProbe(Map, boolean, boolean, List)}, if firstErrorOnly is true only the first validation error is
     * reported, like Adobe Commerce 2.4.3-p2 and later if not in developer mode.
     */
    static Function<String, GraphqlResponse<Query, Error>> commerceProbe(Map<String, String> filterFields,
        boolean quotedTypes, boolean withLocations, boolean firstErrorOnly, List<String> probes) {
        return query -> {
            probes.add(query);
            List<Map<String, Object>> errors = new ArrayList<>();
            String[] lines = query.split("\n");
            // the first line opens the filter, the last one closes it, each other line is <code>:{<field>:""}
            for (int i = 1; i < lines.length - 1; i++) {
                String code = lines[i].substring(0, lines[i].indexOf(':'));
                String field = lines[i].substring(lines[i].indexOf('{') + 1, lines[i].lastIndexOf(':'));
                String filterType = filterFields.get(code);
                if (filterType != null && FILTER_TYPE_FIELDS.get(filterType).contains(field)) {
                    continue;
                }
                String unknownField = filterType != null ? field : code;
                String type = filterType != null ? filterType : "ProductAttributeFilterInput";
                String suggestion = filterType == null && code.startsWith("col") ? "; Did you mean \"color\"?" : ".";
                Map<String, Object> error = new HashMap<>();
                error.put("message", "Field \"" + unknownField + "\" is not defined by type " + (quotedTypes ? "\"" + type + "\""
                    : type) + suggestion);
                if (withLocations) {
                    int column = filterType != null ? code.length() + 3 : 1;
                    error.put("locations", Collections.singletonList(ImmutableMap.of("line", i + 1, "column", column)));
                }
                errors.add(error);
            }
            if (errors.isEmpty()) {
                return response("{\"data\":{\"products\":{\"total_count\":0}}}");
            }
            List<Map<String, Object>> reported = firstErrorOnly ? errors.subList(0, 1) : errors;
            return response(QueryDeserializer.getGson().toJson(ImmutableMap.of("errors", reported)));
        };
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
