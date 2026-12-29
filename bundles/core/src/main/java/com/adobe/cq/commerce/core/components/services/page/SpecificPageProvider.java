/*~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
 ~ Copyright 2026 Adobe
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
package com.adobe.cq.commerce.core.components.services.page;

import org.osgi.annotation.versioning.ProviderType;

import com.adobe.cq.commerce.core.components.models.common.SiteStructure;
import com.adobe.cq.commerce.core.components.services.urls.CategoryUrlFormat;
import com.adobe.cq.commerce.core.components.services.urls.ProductUrlFormat;
import com.day.cq.wcm.api.Page;

/**
 * Service for resolving generic and specific catalog pages for products and categories.
 */
@ProviderType
public interface SpecificPageProvider {

    /**
     * Returns true when the strategy is configured to generate specific page URLs.
     *
     * @return {@code true} if specific page URL generation is enabled, {@code false} otherwise
     */
    boolean isGenerateSpecificPageUrlsEnabled();

    /**
     * Returns the generic product page for the given {@link SiteStructure} and {@link ProductUrlFormat.Params}.
     *
     * @param siteStructure the site structure
     * @param params the product URL format parameters
     * @return the generic product {@link Page}, or {@code null} if none matches
     */
    Page getGenericPage(SiteStructure siteStructure, ProductUrlFormat.Params params);

    /**
     * Returns the generic category page for the given {@link SiteStructure} and {@link CategoryUrlFormat.Params}.
     *
     * @param siteStructure the site structure
     * @param params the category URL format parameters
     * @return the generic category {@link Page}, or {@code null} if none matches
     */
    Page getGenericPage(SiteStructure siteStructure, CategoryUrlFormat.Params params);

    /**
     * Returns a specific product page under the given {@link Page} matching the given {@link ProductUrlFormat.Params}.
     *
     * @param page the root page to search under
     * @param params the product URL format parameters
     * @return the matching specific {@link Page}, or {@code null} if none matches
     */
    Page getSpecificPage(Page page, ProductUrlFormat.Params params);

    /**
     * Returns a specific category page under the given {@link Page} matching the given {@link CategoryUrlFormat.Params}.
     *
     * @param page the root page to search under
     * @param params the category URL format parameters
     * @return the matching specific {@link Page}, or {@code null} if none matches
     */
    Page getSpecificPage(Page page, CategoryUrlFormat.Params params);
}
