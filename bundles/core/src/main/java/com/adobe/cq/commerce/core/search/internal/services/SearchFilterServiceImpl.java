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
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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

@Component(service = { SearchFilterServiceImpl.class, SearchFilterService.class })
@Designate(ocd = SearchFilterServiceImpl.Configuration.class)
public class SearchFilterServiceImpl implements SearchFilterService {

    private static final Logger LOGGER = LoggerFactory.getLogger(SearchFilterServiceImpl.class);

    private static final String INTROSPECTION_NOT_ALLOWED = "introspection is not allowed";
    private static final String FILTER_EQUAL_TYPE = "FilterEqualTypeInput";
    private static final String FILTER_MATCH_TYPE = "FilterMatchTypeInput";
    private static final String FILTER_RANGE_TYPE = "FilterRangeTypeInput";
    private static final String PRODUCT_ATTRIBUTE_FILTER_TYPE = "ProductAttributeFilterInput";
    // Fields of ProductAttributeFilterInput that do not depend on the attribute configuration of Adobe Commerce, all of them are
    // equality filters. sku is configurable, but it is searchable by default and used by CIF to query products.
    private static final List<String> FIXED_FILTER_FIELDS = Collections.unmodifiableList(Arrays.asList("category_uid", "category_id",
        "url_key", "sku"));
    // Fields of ProductAttributeFilterInput in some Adobe Commerce versions that are not product attributes, category_url_path since
    // 2.4.7
    private static final List<String> OPTIONAL_FILTER_FIELDS = Collections.singletonList("category_url_path");
    // The filter types of Adobe Commerce by frontend input type of the attribute, other input types are match filters, see
    // Magento\CatalogGraphQl\Model\Config\FilterAttributeReader::getFilterType()
    private static final Map<String, String> INPUT_TYPE_FILTER_TYPES;
    // The input field of each filter type of ProductAttributeFilterInput used to verify the guessed filter type of a code, no other
    // filter type of Adobe Commerce has this field
    private static final Map<String, String> FILTER_TYPE_PROBE_FIELDS;
    static {
        Map<String, String> inputTypes = new HashMap<>();
        Arrays.asList("price", "date", "datetime").forEach(inputType -> inputTypes.put(inputType, FILTER_RANGE_TYPE));
        Arrays.asList("select", "multiselect", "boolean").forEach(inputType -> inputTypes.put(inputType, FILTER_EQUAL_TYPE));
        INPUT_TYPE_FILTER_TYPES = Collections.unmodifiableMap(inputTypes);
        Map<String, String> probeFields = new HashMap<>();
        probeFields.put(FILTER_EQUAL_TYPE, "eq");
        probeFields.put(FILTER_MATCH_TYPE, "match");
        probeFields.put(FILTER_RANGE_TYPE, "from");
        FILTER_TYPE_PROBE_FIELDS = Collections.unmodifiableMap(probeFields);
    }
    // A field that does not exist in ProductAttributeFilterInput, it marks the end of the probe query, see
    // buildProbeQuery(List, Map)
    private static final String PROBE_FIELD = "cif_filter_type_probe";
    // The codes of the probe query start on the second line
    private static final int PROBE_FIRST_CODE_LINE = 2;
    // Only GraphQL names can be fields of ProductAttributeFilterInput
    private static final Pattern GRAPHQL_NAME = Pattern.compile("[_A-Za-z][_0-9A-Za-z]*");
    // The GraphQL validation error of an unknown input field, the message is the same in all graphql-php versions used by Adobe
    // Commerce except the quotes of the type: 'Field "x" is not defined by type Y.', 'Field "x" is not defined by type Y; Did you
    // mean "z"?' or 'Field "x" is not defined by type "Y".'
    private static final Pattern UNKNOWN_INPUT_FIELD_ERROR = Pattern.compile(
        "Field \"([^\"]+)\" is not defined by type \"?([_A-Za-z][_0-9A-Za-z]*)\"?(?:[.;]|$)");

    @ObjectClassDefinition(name = "CIF Search Filter Service")
    @interface Configuration {

        @AttributeDefinition(
            name = "Enforce POST",
            description = "If enabled, the service uses POST requests to execute the custom "
                + "attribute metadata query and, if GraphQL introspection is disabled, the query that resolves the filter types. This may "
                + "be helpful for catalogs with many custom attributes, where the query string exceeds the size limits of GET requests. "
                + "Defaults to false")
        boolean enforcePost() default false;

        @AttributeDefinition(
            name = "Maximum probe queries",
            description = "If GraphQL introspection is disabled, the maximum number of queries used to resolve the filter types of "
                + "the requested or the aggregated attributes of a product search. Usually one query is needed. Adobe Commerce "
                + "2.4.3-p2 and later report only the first GraphQL validation error if not in developer mode, then one more query "
                + "is needed for each requested code that is not a filter, e.g. tracking parameters. Codes that are not resolved "
                + "within this limit are ignored. Defaults to 10")
        int maxProbeQueries() default DEFAULT_MAX_PROBE_QUERIES;

    }

    static final int DEFAULT_MAX_PROBE_QUERIES = 10;

    private boolean enforcePost;
    private int maxProbeQueries = DEFAULT_MAX_PROBE_QUERIES;
    private final AtomicBoolean introspectionWarnLogged = new AtomicBoolean();
    private final AtomicBoolean probeErrorLogged = new AtomicBoolean();

    /**
     * The search filters available in the commerce backend.
     */
    public static final class AvailableFilters {

        private final List<FilterAttributeMetadata> filters;
        private final List<Error> errors;
        private final boolean introspectionDisabled;

        public AvailableFilters(List<FilterAttributeMetadata> filters, List<Error> errors, boolean introspectionDisabled) {
            this.filters = filters;
            this.errors = errors;
            this.introspectionDisabled = introspectionDisabled;
        }

        public List<FilterAttributeMetadata> getFilters() {
            return filters;
        }

        public List<Error> getErrors() {
            return errors;
        }

        /**
         * @return {@code true} if GraphQL introspection is disabled in the commerce backend, then {@link #getFilters()} contains
         *         only the fields of {@code ProductAttributeFilterInput} that do not depend on the attribute configuration, the
         *         filters of other attributes have to be resolved with
         *         {@link SearchFilterServiceImpl#retrieveAttributeFilters(SlingHttpServletRequest, Page, Collection)}
         */
        public boolean isIntrospectionDisabled() {
            return introspectionDisabled;
        }
    }

    @Activate
    protected void activate(Configuration configuration) {
        enforcePost = configuration.enforcePost();
        maxProbeQueries = Math.max(1, configuration.maxProbeQueries());
    }

    /**
     * {@inheritDoc}
     * <p>
     * If GraphQL introspection is disabled in the commerce backend, only the fields of {@code ProductAttributeFilterInput} that
     * do not depend on the attribute configuration are returned. The product search of CIF resolves the filters of the requested
     * and aggregated attributes instead, see
     * {@link #retrieveAttributeFilters(SlingHttpServletRequest, Page, Collection)}.
     */
    @Override
    public List<FilterAttributeMetadata> retrieveCurrentlyAvailableCommerceFilters(final Page page) {
        // This is used to configure the cache in the GraphqlClient with a cache name of
        // --> com.adobe.cq.commerce.core.search.services.SearchFilterService
        return Optional.ofNullable(page.adaptTo(Resource.class))
            .map(r -> new SyntheticResource(r.getResourceResolver(), r.getPath(), SearchFilterService.class.getName()))
            .map(r -> r.adaptTo(MagentoGraphqlClient.class))
            .map(magentoGraphqlClient -> retrieveCurrentlyAvailableCommerceFiltersInfo(magentoGraphqlClient).getFilters())
            .orElseGet(Collections::emptyList);
    }

    public AvailableFilters retrieveCurrentlyAvailableCommerceFiltersInfo(final SlingHttpServletRequest request, Page page) {
        MagentoGraphqlClient magentoGraphqlClient = getMagentoGraphqlClient(request, page);
        if (magentoGraphqlClient != null) {
            return retrieveCurrentlyAvailableCommerceFiltersInfo(magentoGraphqlClient);
        }
        return new AvailableFilters(Collections.emptyList(), Collections.emptyList(), false);
    }

    /**
     * Returns the search filters of the given codes, used when GraphQL introspection is disabled in the commerce backend. Adobe
     * Commerce itself resolves which codes are fields of {@code ProductAttributeFilterInput} and their filter types, from the
     * validation errors of probe queries, see {@link #buildProbeQuery(List, Map)}. That works for all fields, also the ones not
     * backed by a product attribute, in all Adobe Commerce versions with {@code ProductAttributeFilterInput}, i.e. 2.3.4 and later.
     * Codes that are not filter fields are ignored, like with introspection.
     *
     * @param request the current request
     * @param page the current page
     * @param codes the codes, e.g. the request parameters or the attribute codes of the aggregations of a product search
     * @return the search filters of the given codes and the transport errors of the queries
     */
    public AvailableFilters retrieveAttributeFilters(final SlingHttpServletRequest request, Page page, Collection<String> codes) {
        // sorted, to get the same queries and cache entries for the same codes
        Set<String> candidates = codes == null ? Collections.emptySet()
            : codes.stream()
                .filter(code -> code != null && GRAPHQL_NAME.matcher(code).matches() && !PROBE_FIELD.equals(code))
                .collect(Collectors.toCollection(TreeSet::new));
        MagentoGraphqlClient magentoGraphqlClient = candidates.isEmpty() ? null : getMagentoGraphqlClient(request, page);
        if (magentoGraphqlClient == null) {
            return new AvailableFilters(Collections.emptyList(), Collections.emptyList(), true);
        }

        List<Error> errors = new ArrayList<>();
        Map<String, Attribute> attributes = fetchAvailableAttributeMetadata(magentoGraphqlClient, candidates, errors);
        // The fixed filter fields and the product attributes are probed first, then the optional filter fields and last the other
        // codes, e.g. tracking parameters, which are rarely filter fields. Adobe Commerce 2.4.3-p2+ reports only the first validation
        // error of a query, so each code that is not a filter field costs a probe query: the order makes sure that the filter fields
        // are resolved first, independent of the number of other codes. The metadata query also returns items without input type
        // for codes that are not product attributes.
        Map<String, String> guessedFilterTypes = new LinkedHashMap<>();
        candidates.stream()
            .filter(code -> FIXED_FILTER_FIELDS.contains(code) || isProductAttribute(attributes.get(code)))
            .forEach(code -> guessedFilterTypes.put(code, guessFilterType(code, attributes.get(code))));
        candidates.stream()
            .filter(OPTIONAL_FILTER_FIELDS::contains)
            .forEach(code -> guessedFilterTypes.putIfAbsent(code, FILTER_EQUAL_TYPE));
        candidates.forEach(code -> guessedFilterTypes.putIfAbsent(code, FILTER_EQUAL_TYPE));

        FilterAttributeMetadataConverter converter = new FilterAttributeMetadataConverter(new ArrayList<>(attributes.values()));
        List<FilterAttributeMetadata> filters = probeFilterTypes(magentoGraphqlClient, guessedFilterTypes, errors).entrySet().stream()
            .map(filterType -> new __InputValue().setName(filterType.getKey()).setType(new __Type().setName(filterType.getValue())))
            .map(converter)
            .collect(Collectors.toList());
        return new AvailableFilters(filters, errors, true);
    }

    /**
     * Guesses the filter type of a code like Adobe Commerce, see
     * {@code Magento\CatalogGraphQl\Model\Config\FilterAttributeReader::getFilterType()}. The guess is verified by the probe
     * queries. Codes without input type are not product attributes, the filter fields of Adobe Commerce that are not product
     * attributes, e.g. {@code category_url_path} since 2.4.7, are equality filters.
     */
    private static String guessFilterType(String code, Attribute attribute) {
        if (!isProductAttribute(attribute) || FIXED_FILTER_FIELDS.contains(code)) {
            return FILTER_EQUAL_TYPE;
        }
        return INPUT_TYPE_FILTER_TYPES.getOrDefault(attribute.getInputType(), FILTER_MATCH_TYPE);
    }

    private static boolean isProductAttribute(Attribute attribute) {
        return attribute != null && attribute.getInputType() != null;
    }

    /**
     * Builds a query that filters products by each code with the field of its guessed filter type, e.g.
     *
     * <pre>
     * {products(filter:{
     * color:{eq:""}
     * name:{match:""}
     * cif_filter_type_probe:{eq:""}
     * }){total_count}}
     * </pre>
     *
     * The last filter, {@value #PROBE_FIELD}, does not exist, so the query always fails the GraphQL validation and is never
     * executed. Adobe Commerce reports the validation errors in the order of the query:
     * <ul>
     * <li>{@code Field "<code>" is not defined by type ProductAttributeFilterInput.} if the code is not a filter field</li>
     * <li>{@code Field "<field>" is not defined by type <filter type>.} if the code is a filter field of another filter type than
     * guessed, the error location is the line of the code</li>
     * <li>{@code Field "cif_filter_type_probe" is not defined by type ProductAttributeFilterInput.} always, as last error</li>
     * </ul>
     * The codes without error are filter fields of the guessed filter type. The codes must be GraphQL names, one code per line
     * starting on line {@value #PROBE_FIRST_CODE_LINE}.
     */
    private static String buildProbeQuery(List<String> codes, Map<String, String> guessedFilterTypes) {
        StringBuilder query = new StringBuilder("{products(filter:{");
        codes.forEach(code -> query.append('\n').append(code).append(":{")
            .append(FILTER_TYPE_PROBE_FIELDS.get(guessedFilterTypes.get(code))).append(":\"\"}"));
        query.append('\n').append(PROBE_FIELD).append(":{").append(FILTER_TYPE_PROBE_FIELDS.get(FILTER_EQUAL_TYPE)).append(":\"\"}");
        return query.append("\n}){total_count}}").toString();
    }

    /**
     * Returns the filter types of the given codes that are fields of {@code ProductAttributeFilterInput}, sorted by code. Adobe
     * Commerce 2.4.3-p2 and later report only the first validation error if not in developer mode, then the codes after the first
     * error are probed again, until all codes are resolved or {@link #maxProbeQueries} queries were executed. If the products
     * filter is another input type, e.g. {@code ProductFilterInput} before Adobe Commerce 2.3.4, or the validation errors are not
     * recognized, e.g. because their messages changed, the remaining codes are not resolved and an error is logged.
     *
     * @param guessedFilterTypes the guessed filter types by code, in the order to probe the codes
     */
    private Map<String, String> probeFilterTypes(MagentoGraphqlClient magentoGraphqlClient, Map<String, String> guessedFilterTypes,
        List<Error> errors) {
        Map<String, String> filterTypes = new TreeMap<>();
        List<String> remaining = new ArrayList<>(guessedFilterTypes.keySet());
        boolean oneByOne = false;
        String unexpectedError = null;
        for (int queries = 0; queries < maxProbeQueries && !remaining.isEmpty(); queries++) {
            List<String> codes = oneByOne ? remaining.subList(0, 1) : remaining;
            GraphqlResponse<Query, Error> response = execute(magentoGraphqlClient, buildProbeQuery(codes, guessedFilterTypes));

            // the index of each code with an error, mapped to its filter type or to null if it is not a filter field
            TreeMap<Integer, String> resolved = new TreeMap<>();
            boolean complete = false;
            boolean unlocated = false;
            String unsupported = null;
            for (Error error : CollectionUtils.emptyIfNull(response.getErrors())) {
                Matcher matcher = error != null && error.getMessage() != null ? UNKNOWN_INPUT_FIELD_ERROR.matcher(error.getMessage())
                    : null;
                if (matcher == null || !matcher.find()) {
                    collectError(error, errors);
                } else if (PRODUCT_ATTRIBUTE_FILTER_TYPE.equals(matcher.group(2))) {
                    if (PROBE_FIELD.equals(matcher.group(1))) {
                        complete = true;
                    } else if (codes.contains(matcher.group(1))) {
                        resolved.put(codes.indexOf(matcher.group(1)), null);
                    } else {
                        collectError(error, errors);
                    }
                } else if (FILTER_TYPE_PROBE_FIELDS.containsValue(matcher.group(1))) {
                    int index = getProbedIndex(codes, guessedFilterTypes, matcher.group(1), error);
                    if (index >= 0) {
                        resolved.put(index, matcher.group(2));
                    } else {
                        unlocated = true;
                    }
                } else {
                    // a code or the probe field is not a field of another filter input than ProductAttributeFilterInput, e.g. of
                    // ProductFilterInput, the products filter of Adobe Commerce before 2.3.4, which is not supported
                    collectError(error, errors);
                    unsupported = unsupported != null ? unsupported : error.getMessage();
                }
            }
            if (unsupported != null) {
                unexpectedError = unsupported;
                break;
            }

            // the codes before the first reported error have the guessed filter type, all codes if all errors were reported
            int confirmed = 0;
            if (!unlocated && complete) {
                confirmed = codes.size();
            } else if (!unlocated && !resolved.isEmpty()) {
                confirmed = resolved.firstKey();
            }
            List<String> next = new ArrayList<>();
            for (int i = 0; i < codes.size(); i++) {
                String code = codes.get(i);
                if (resolved.containsKey(i)) {
                    Optional.ofNullable(resolved.get(i)).ifPresent(filterType -> filterTypes.put(code, filterType));
                } else if (i < confirmed) {
                    filterTypes.put(code, guessedFilterTypes.get(code));
                } else {
                    next.add(code);
                }
            }
            next.addAll(remaining.subList(codes.size(), remaining.size()));

            if (unlocated && !oneByOne) {
                // without error locations the filter type errors of several codes cannot be assigned to the codes, then the codes
                // are probed one by one
                oneByOne = true;
            } else if (next.size() == remaining.size()) {
                // unexpected response, transport errors are returned to the caller, other responses are not supported
                unexpectedError = getUnexpectedError(response);
                break;
            }
            remaining = next;
        }

        if (unexpectedError != null) {
            logProbeError(remaining, unexpectedError);
        } else if (!remaining.isEmpty()) {
            LOGGER.debug("The filter types of {} could not be resolved, they are ignored", remaining);
        }
        return filterTypes;
    }

    /**
     * Returns the first error message of a probe response that resolved no code, or {@code null} if the response contains a
     * transport error.
     */
    private static String getUnexpectedError(GraphqlResponse<Query, Error> response) {
        List<Error> responseErrors = CollectionUtils.emptyIfNull(response.getErrors()).stream()
            .filter(Objects::nonNull)
            .collect(Collectors.toList());
        if (responseErrors.stream().anyMatch(error -> MagentoGraphqlClient.RUNTIME_ERROR_CATEGORY.equals(error.getCategory()))) {
            return null;
        }
        return responseErrors.stream()
            .map(Error::getMessage)
            .filter(StringUtils::isNotBlank)
            .findFirst()
            .orElse("no GraphQL validation error was returned");
    }

    // without a recognized validation error the filters of the codes are missing, which should not go unnoticed
    private void logProbeError(List<String> codes, String error) {
        logOnce(probeErrorLogged, LOGGER::error, "The filter types of " + codes + " could not be resolved from the GraphQL "
            + "validation errors of the probe query, their search filters are missing. The products filter or the validation error "
            + "messages of this Adobe Commerce version may not be supported: " + StringUtils.replaceChars(error, "\r\n", "  "));
    }

    /**
     * Returns the index of the code at the line of the given filter type error, or of the only code, or -1 if the error is not
     * located at a code probed with the given field.
     */
    private static int getProbedIndex(List<String> codes, Map<String, String> guessedFilterTypes, String field, Error error) {
        Integer line = codes.size() == 1 ? Integer.valueOf(PROBE_FIRST_CODE_LINE)
            : CollectionUtils.emptyIfNull(error.getLocations()).stream()
                .filter(Objects::nonNull)
                .map(Error.Location::getLine)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
        int index = line != null ? line - PROBE_FIRST_CODE_LINE : -1;
        return index >= 0 && index < codes.size() && field.equals(FILTER_TYPE_PROBE_FIELDS.get(guessedFilterTypes.get(codes.get(
            index)))) ? index : -1;
    }

    // the errors of the lenient queries are expected, only transport failures are returned like the errors of the other queries
    private static void collectError(Error error, List<Error> errors) {
        if (error == null) {
            return;
        }
        LOGGER.debug("An error has occurred: {} ({})", error.getMessage(), error.getCategory());
        if (MagentoGraphqlClient.RUNTIME_ERROR_CATEGORY.equals(error.getCategory())) {
            errors.add(error);
        }
    }

    private MagentoGraphqlClient getMagentoGraphqlClient(final SlingHttpServletRequest request, Page page) {
        // This is used to configure the cache in the GraphqlClient with a cache name of
        // --> com.adobe.cq.commerce.core.search.services.SearchFilterService
        Resource r = page.adaptTo(Resource.class);
        if (r == null) {
            return null;
        }
        SyntheticResource syntheticResource = new SyntheticResource(r.getResourceResolver(), r.getPath(), SearchFilterService.class
            .getName());
        SlingHttpServletRequestWrapper slingHttpServletRequestWrapper = new SlingHttpServletRequestWrapper(request) {
            @Override
            public Resource getResource() {
                return syntheticResource;
            }
        };
        return slingHttpServletRequestWrapper.adaptTo(MagentoGraphqlClient.class);
    }

    private AvailableFilters retrieveCurrentlyAvailableCommerceFiltersInfo(MagentoGraphqlClient magentoGraphqlClient) {
        // First we query Magento for the required attribute and filter information
        final Pair<List<__InputValue>, List<Error>> availableFiltersInfo = fetchAvailableSearchFilters(magentoGraphqlClient);
        if (isIntrospectionNotAllowed(availableFiltersInfo.getRight())) {
            logOnce(introspectionWarnLogged, LOGGER::warn, "GraphQL introspection is not allowed, the search filters are resolved "
                + "from the validation errors of probe queries");
            List<FilterAttributeMetadata> fixedFilters = FIXED_FILTER_FIELDS.stream()
                .map(code -> new __InputValue().setName(code).setType(new __Type().setName(FILTER_EQUAL_TYPE)))
                .map(new FilterAttributeMetadataConverter(Collections.emptyList()))
                .collect(Collectors.toList());
            return new AvailableFilters(fixedFilters, Collections.emptyList(), true);
        }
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
        return new AvailableFilters(availableFiltersInfo.getLeft().stream().map(converter).collect(Collectors.toList()), errors,
            false);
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

        final GraphqlResponse<Query, Error> response = executeAttributeMetadataQuery(magentoGraphqlClient, availableFilters.stream()
            .map(__InputValue::getName).collect(Collectors.toList()));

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
     * Fetches the metadata of the given codes by attribute code, codes without metadata (e.g. filter fields that are not product
     * attributes or codes that are not attributes, which are returned as errors) are ignored.
     */
    private Map<String, Attribute> fetchAvailableAttributeMetadata(final MagentoGraphqlClient magentoGraphqlClient,
        final Collection<String> codes, final List<Error> errors) {
        final GraphqlResponse<Query, Error> response = executeAttributeMetadataQuery(magentoGraphqlClient, codes);

        CollectionUtils.emptyIfNull(response.getErrors()).forEach(err -> collectError(err, errors));

        Map<String, Attribute> attributes = new LinkedHashMap<>();
        CustomAttributeMetadata cam = response.getData() != null ? response.getData().getCustomAttributeMetadata() : null;
        if (cam != null) {
            CollectionUtils.emptyIfNull(cam.getItems()).stream()
                .filter(attribute -> attribute != null && attribute.getAttributeCode() != null)
                .forEach(attribute -> attributes.putIfAbsent(attribute.getAttributeCode(), attribute));
        }
        return attributes;
    }

    private GraphqlResponse<Query, Error> executeAttributeMetadataQuery(final MagentoGraphqlClient magentoGraphqlClient,
        final Collection<String> codes) {
        List<AttributeInput> attributeInputs = codes.stream().map(code -> {
            AttributeInput attributeInput = new AttributeInput();
            attributeInput.setAttributeCode(code);
            attributeInput.setEntityType("4");
            return attributeInput;
        }).collect(Collectors.toList());

        CustomAttributeMetadataQueryDefinition queryArgs = attributeQuery -> attributeQuery
            .items(_queryBuilder -> _queryBuilder
                .attributeCode()
                .attributeType()
                .inputType());
        final QueryQuery attributeQuery = Operations.query(query -> query.customAttributeMetadata(attributeInputs, queryArgs));

        return execute(magentoGraphqlClient, attributeQuery.toString());
    }

    private GraphqlResponse<Query, Error> execute(final MagentoGraphqlClient magentoGraphqlClient, String query) {
        return enforcePost
            ? magentoGraphqlClient.execute(query, HttpMethod.POST)
            : magentoGraphqlClient.execute(query);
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
            return Pair.of(Collections.emptyList(), response.getErrors());
        }

        __Type type = response.getData().__getType();
        return Pair.of(type != null ? type.getInputFields() : Collections.emptyList(), Collections.emptyList());
    }

    private static boolean isIntrospectionNotAllowed(List<Error> errors) {
        return errors != null && errors.stream().anyMatch(err -> StringUtils.containsIgnoreCase(err.getMessage(),
            INTROSPECTION_NOT_ALLOWED));
    }

    // the fallback runs for every uncached search request, so the message is logged only once at the given level
    private static void logOnce(AtomicBoolean logged, Consumer<String> log, String message) {
        if (logged.compareAndSet(false, true)) {
            log.accept(message + " (repeated occurrences are logged at DEBUG level)");
        } else {
            LOGGER.debug(message);
        }
    }
}
