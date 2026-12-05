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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.sling.api.SlingHttpServletRequest;
import org.apache.sling.api.resource.Resource;
import org.apache.sling.api.resource.SyntheticResource;
import org.apache.sling.api.wrappers.SlingHttpServletRequestWrapper;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.Designate;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.adobe.cq.commerce.core.components.client.MagentoGraphqlClient;
import com.adobe.cq.commerce.core.search.internal.converters.FilterAttributeMetadataConverter;
import com.adobe.cq.commerce.core.search.models.FilterAttributeMetadata;
import com.adobe.cq.commerce.core.search.services.SearchFilterService;
import com.adobe.cq.commerce.graphql.client.GraphqlResponse;
import com.adobe.cq.commerce.graphql.client.HttpMethod;
import com.adobe.cq.commerce.magento.graphql.Attribute;
import com.adobe.cq.commerce.magento.graphql.AttributeInput;
import com.adobe.cq.commerce.magento.graphql.CustomAttributeMetadata;
import com.adobe.cq.commerce.magento.graphql.CustomAttributeMetadataQueryDefinition;
import com.adobe.cq.commerce.magento.graphql.Operations;
import com.adobe.cq.commerce.magento.graphql.Query;
import com.adobe.cq.commerce.magento.graphql.QueryQuery;
import com.adobe.cq.commerce.magento.graphql.__InputValue;
import com.adobe.cq.commerce.magento.graphql.__Type;
import com.adobe.cq.commerce.magento.graphql.__TypeQuery;
import com.adobe.cq.commerce.magento.graphql.__TypeQueryDefinition;
import com.adobe.cq.commerce.magento.graphql.gson.Error;
import com.day.cq.wcm.api.Page;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

@Component(service = { SearchFilterServiceImpl.class, SearchFilterService.class })
@Designate(ocd = SearchFilterServiceImpl.Configuration.class)
public class SearchFilterServiceImpl implements SearchFilterService {

    private static final Logger LOGGER = LoggerFactory.getLogger(SearchFilterServiceImpl.class);

    private static final String INTROSPECTION_NOT_ALLOWED = "introspection is not allowed";
    private static final String FILTER_EQUAL_TYPE = "FilterEqualTypeInput";
    private static final String FILTER_RANGE_TYPE = "FilterRangeTypeInput";
    private static final String FILTER_MATCH_TYPE = "FilterMatchTypeInput";
    private static final String ATTRIBUTES_LIST_FIELD = "attributesList";
    static final String ATTRIBUTES_LIST_QUERY = "{" + ATTRIBUTES_LIST_FIELD + "_custom_:" + ATTRIBUTES_LIST_FIELD
        + "(entityType:CATALOG_PRODUCT){items{code frontend_input options{value} ...on CatalogAttributeMetadata{is_filterable "
        + "is_searchable is_visible_in_advanced_search}}}}";
    // Fields Adobe Commerce always defines on ProductAttributeFilterInput, all of them are equality filters
    private static final List<String> STATIC_FILTER_FIELDS = Collections.unmodifiableList(Arrays.asList("category_uid", "category_id",
        "category_url_path", "url_key", "sku"));

    @ObjectClassDefinition(name = "CIF Search Filter Service")
    @interface Configuration {

        @AttributeDefinition(
            name = "Enforce POST",
            description = "If enabled, the service uses POST requests to execute the custom "
                + "attribute metadata query. This may be helpful for catalogs with many custom attributes, where the query string exceeds "
                + "the size limits of GET requests. Defaults to false")
        boolean enforcePost() default false;

    }

    private boolean enforcePost;
    private final AtomicBoolean attributesListWarnLogged = new AtomicBoolean();
    private final AtomicBoolean staticFiltersWarnLogged = new AtomicBoolean();

    @Activate
    protected void activate(Configuration configuration) {
        enforcePost = configuration.enforcePost();
    }

    @Override
    public List<FilterAttributeMetadata> retrieveCurrentlyAvailableCommerceFilters(final Page page) {
        // This is used to configure the cache in the GraphqlClient with a cache name of
        // --> com.adobe.cq.commerce.core.search.services.SearchFilterService
        return Optional.ofNullable(page.adaptTo(Resource.class))
            .map(r -> new SyntheticResource(r.getResourceResolver(), r.getPath(), SearchFilterService.class.getName()))
            .map(r -> r.adaptTo(MagentoGraphqlClient.class))
            .map(magentoGraphqlClient -> retrieveCurrentlyAvailableCommerceFiltersInfo(magentoGraphqlClient).getLeft())
            .orElseGet(Collections::emptyList);
    }

    public Pair<List<FilterAttributeMetadata>, List<Error>> retrieveCurrentlyAvailableCommerceFiltersInfo(
        final SlingHttpServletRequest request, Page page) {
        // This is used to configure the cache in the GraphqlClient with a cache name of
        // --> com.adobe.cq.commerce.core.search.services.SearchFilterService
        Resource r = page.adaptTo(Resource.class);
        if (r != null) {
            SyntheticResource syntheticResource = new SyntheticResource(r.getResourceResolver(), r.getPath(), SearchFilterService.class
                .getName());
            SlingHttpServletRequestWrapper slingHttpServletRequestWrapper = new SlingHttpServletRequestWrapper(request) {
                @Override
                public Resource getResource() {
                    return syntheticResource;
                }
            };
            MagentoGraphqlClient magentoGraphqlClient = slingHttpServletRequestWrapper.adaptTo(MagentoGraphqlClient.class);
            if (magentoGraphqlClient != null) {
                Pair<List<FilterAttributeMetadata>, List<Error>> filterAttributeMetadataInfo = retrieveCurrentlyAvailableCommerceFiltersInfo(
                    magentoGraphqlClient);
                return filterAttributeMetadataInfo;
            }
        }
        return Pair.of(Collections.emptyList(), Collections.emptyList());
    }

    private Pair<List<FilterAttributeMetadata>, List<Error>> retrieveCurrentlyAvailableCommerceFiltersInfo(
        MagentoGraphqlClient magentoGraphqlClient) {
        // First we query Magento for the required attribute and filter information
        final Pair<List<__InputValue>, List<Error>> availableFiltersInfo = fetchAvailableSearchFilters(magentoGraphqlClient);
        final Pair<List<Attribute>, List<Error>> attributesInfo = fetchAttributeMetadata(magentoGraphqlClient, availableFiltersInfo
            .getLeft());
        final List<Error> errors = new ArrayList<>();
        if (availableFiltersInfo.getRight() != null) {
            errors.addAll(availableFiltersInfo.getRight());
        }
        if (attributesInfo.getRight() != null) {
            errors.addAll(attributesInfo.getRight());
        }
        // Then we combine this data into a useful set of data usable by other systems
        FilterAttributeMetadataConverter converter = new FilterAttributeMetadataConverter(attributesInfo.getLeft());
        return Pair.of(availableFiltersInfo.getLeft().stream().map(converter).collect(Collectors.toList()), errors);
    }

    private Pair<List<Attribute>, List<Error>> fetchAttributeMetadata(final MagentoGraphqlClient magentoGraphqlClient,
        final List<__InputValue> availableFilters) {

        if (magentoGraphqlClient == null) {
            LOGGER.error("MagentoGraphQL client is null, unable to make query to fetch attribute metadata.");
            return Pair.of(Collections.emptyList(), Collections.emptyList());
        }

        if (availableFilters.isEmpty()) {
            return Pair.of(Collections.emptyList(), Collections.emptyList());
        }

        List<AttributeInput> attributeInputs = availableFilters.stream().map(inputField -> {
            AttributeInput attributeInput = new AttributeInput();
            attributeInput.setAttributeCode(inputField.getName());
            attributeInput.setEntityType("4");
            return attributeInput;
        }).collect(Collectors.toList());

        CustomAttributeMetadataQueryDefinition queryArgs = attributeQuery -> attributeQuery
            .items(_queryBuilder -> _queryBuilder
                .attributeCode()
                .attributeType()
                .inputType());
        final QueryQuery attributeQuery = Operations.query(query -> query.customAttributeMetadata(attributeInputs, queryArgs));

        final GraphqlResponse<Query, Error> response = enforcePost
            ? magentoGraphqlClient.execute(attributeQuery.toString(), HttpMethod.POST)
            : magentoGraphqlClient.execute(attributeQuery.toString());

        // If there are errors we'll log them and return a safe but empty list
        if (CollectionUtils.isNotEmpty(response.getErrors())) {
            response.getErrors()
                .forEach(err -> LOGGER.debug("An error has occurred: {} ({})", err.getMessage(), err.getCategory()));
            return Pair.of(Collections.emptyList(), response.getErrors());
        }

        CustomAttributeMetadata cam = response.getData().getCustomAttributeMetadata();
        return Pair.of(cam != null ? response.getData().getCustomAttributeMetadata().getItems() : Collections.emptyList(),
            Collections.emptyList());
    }

    /**
     * Fetches a list of available search filters from the commerce backend.
     *
     * @param magentoGraphqlClient client for making Magento GraphQL requests
     * @return key value pair of the attribute code or identifier and filter type for that attribute
     */
    private Pair<List<__InputValue>, List<Error>> fetchAvailableSearchFilters(final MagentoGraphqlClient magentoGraphqlClient) {

        if (magentoGraphqlClient == null) {
            LOGGER.error("MagentoGraphQL client is null, unable to make introspection call to fetch available filter attributes.");
            return Pair.of(Collections.emptyList(), Collections.emptyList());
        }

        __TypeQueryDefinition typeQuery = q -> q
            .name()
            .description()
            .inputFields(i -> i
                .name()
                .type(__TypeQuery::name));

        String query = Operations.query(q -> q.__type("ProductAttributeFilterInput", typeQuery)).toString();

        final GraphqlResponse<Query, Error> response = magentoGraphqlClient.execute(query);

        // If there are errors in the response we'll log them out and return a safe but empty value
        if (CollectionUtils.isNotEmpty(response.getErrors())) {
            response.getErrors()
                .forEach(err -> LOGGER.debug("An error has occurred: {} ({})", err.getMessage(), err.getCategory()));
            if (isIntrospectionNotAllowed(response.getErrors())) {
                return Pair.of(fetchFilterFieldsWithoutIntrospection(magentoGraphqlClient), Collections.emptyList());
            }
            return Pair.of(Collections.emptyList(), response.getErrors());
        }

        __Type type = response.getData().__getType();
        return Pair.of(type != null ? type.getInputFields() : Collections.emptyList(), Collections.emptyList());
    }

    private static boolean isIntrospectionNotAllowed(List<Error> errors) {
        return errors.stream().anyMatch(err -> err != null && StringUtils.containsIgnoreCase(err.getMessage(),
            INTROSPECTION_NOT_ALLOWED));
    }

    /**
     * Builds the fields of {@code ProductAttributeFilterInput} without introspection, the same way Adobe Commerce builds that
     * input type: the static fields plus all product attributes that are filterable, or searchable and visible in advanced
     * search. If the attribute list cannot be fetched (e.g. Adobe Commerce older than 2.4.7), only the static fields are
     * returned.
     *
     * @param magentoGraphqlClient client for making Magento GraphQL requests
     * @return the fields of {@code ProductAttributeFilterInput}
     */
    private List<__InputValue> fetchFilterFieldsWithoutIntrospection(final MagentoGraphqlClient magentoGraphqlClient) {
        Map<String, String> filterFields = new LinkedHashMap<>();

        // attributesList is not part of the generated schema classes, the _custom_ alias suffix makes the response
        // deserializer accept it and store the raw JSON under the field name
        final GraphqlResponse<Query, Error> response = enforcePost
            ? magentoGraphqlClient.execute(ATTRIBUTES_LIST_QUERY, HttpMethod.POST)
            : magentoGraphqlClient.execute(ATTRIBUTES_LIST_QUERY);

        JsonElement items = null;
        if (CollectionUtils.isEmpty(response.getErrors()) && response.getData() != null) {
            Object attributesList = response.getData().get(ATTRIBUTES_LIST_FIELD);
            items = attributesList instanceof JsonObject ? ((JsonObject) attributesList).get("items") : null;
        }

        if (items != null && items.isJsonArray()) {
            for (JsonElement item : items.getAsJsonArray()) {
                if (item != null && item.isJsonObject() && isFilterAttribute(item.getAsJsonObject())) {
                    String code = getString(item.getAsJsonObject(), "code");
                    filterFields.put(code, getFilterType(code, getString(item.getAsJsonObject(), "frontend_input")));
                }
            }
            logWarnOnce(attributesListWarnLogged,
                "GraphQL introspection is not allowed, the search filters were built from the product attributes list");
        } else {
            String reason = CollectionUtils.isNotEmpty(response.getErrors())
                ? response.getErrors().stream().filter(Objects::nonNull).map(Error::getMessage).collect(Collectors.joining("; "))
                : "no attributes returned";
            logWarnOnce(staticFiltersWarnLogged, "GraphQL introspection is not allowed and the product attributes list could not be "
                + "fetched, only the static search filters {} are available: {}", STATIC_FILTER_FIELDS, reason);
        }

        STATIC_FILTER_FIELDS.forEach(code -> filterFields.put(code, FILTER_EQUAL_TYPE));

        return filterFields.entrySet().stream()
            .map(e -> new __InputValue().setName(e.getKey()).setType(new __Type().setName(e.getValue())))
            .collect(Collectors.toList());
    }

    // the fallback runs for every uncached search request, so each outcome is logged as warning only once
    private static void logWarnOnce(AtomicBoolean logged, String message, Object... args) {
        if (logged.compareAndSet(false, true)) {
            LOGGER.warn(message + " (repeated occurrences are logged at DEBUG level)", args);
        } else {
            LOGGER.debug(message, args);
        }
    }

    private static boolean isFilterAttribute(JsonObject attribute) {
        if (StringUtils.isBlank(getString(attribute, "code"))) {
            return false;
        }
        boolean filterable = getBoolean(attribute, "is_filterable");
        boolean searchable = getBoolean(attribute, "is_searchable") && getBoolean(attribute, "is_visible_in_advanced_search");
        if (!filterable && !searchable) {
            return false;
        }
        // Adobe Commerce excludes user-defined select attributes without options, attributesList returns the options of
        // system attributes from their source model
        JsonElement options = attribute.get("options");
        boolean hasOptions = options != null && options.isJsonArray() && options.getAsJsonArray().size() > 0;
        return !"select".equalsIgnoreCase(getString(attribute, "frontend_input")) || hasOptions;
    }

    private static String getFilterType(String code, String frontendInput) {
        if ("sku".equals(code)) {
            return FILTER_EQUAL_TYPE;
        }
        String input = StringUtils.lowerCase(frontendInput, Locale.ROOT);
        if ("select".equals(input) || "multiselect".equals(input) || "boolean".equals(input)) {
            return FILTER_EQUAL_TYPE;
        }
        if ("price".equals(input) || "date".equals(input) || "datetime".equals(input)) {
            return FILTER_RANGE_TYPE;
        }
        return FILTER_MATCH_TYPE;
    }

    private static String getString(JsonObject object, String member) {
        JsonElement value = object.get(member);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : null;
    }

    private static boolean getBoolean(JsonObject object, String member) {
        JsonElement value = object.get(member);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean() && value.getAsBoolean();
    }
}
