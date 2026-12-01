/*
 * Copyright 2021 EPAM Systems
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.epam.reportportal.extension.monday;

import com.apollographql.java.client.ApolloClient;
import com.epam.reportportal.base.core.events.domain.PluginUploadedEvent;
import com.epam.reportportal.base.infrastructure.persistence.binary.DataStoreService;
import com.epam.reportportal.base.infrastructure.persistence.dao.IntegrationRepository;
import com.epam.reportportal.base.infrastructure.persistence.dao.IntegrationTypeRepository;
import com.epam.reportportal.base.infrastructure.persistence.dao.LogRepository;
import com.epam.reportportal.base.infrastructure.persistence.dao.ProjectRepository;
import com.epam.reportportal.base.infrastructure.persistence.dao.ProjectUserRepository;
import com.epam.reportportal.base.infrastructure.persistence.dao.TestItemRepository;
import com.epam.reportportal.base.infrastructure.persistence.dao.TicketRepository;
import com.epam.reportportal.base.infrastructure.persistence.dao.organization.OrganizationRepository;
import com.epam.reportportal.base.infrastructure.persistence.dao.organization.OrganizationUserRepository;
import com.epam.reportportal.extension.CommonPluginCommand;
import com.epam.reportportal.extension.IntegrationGroupEnum;
import com.epam.reportportal.extension.NamedPluginCommand;
import com.epam.reportportal.extension.PluginCommand;
import com.epam.reportportal.extension.ReportPortalExtensionPoint;
import com.epam.reportportal.extension.bugtracking.BtsActivityPublisher;
import com.epam.reportportal.extension.command.ExtensionCommand;
import com.epam.reportportal.extension.common.IntegrationTypeProperties;
import com.epam.reportportal.extension.monday.client.GraphQLExecutor;
import com.epam.reportportal.extension.monday.client.MondayClientProvider;
import com.epam.reportportal.extension.monday.command.GetIssueCommand;
import com.epam.reportportal.extension.monday.command.GetIssueFieldsCommand;
import com.epam.reportportal.extension.monday.command.GetIssueTypesCommand;
import com.epam.reportportal.extension.monday.command.PostTicketCommand;
import com.epam.reportportal.extension.monday.command.RetrieveCreationParamsCommand;
import com.epam.reportportal.extension.monday.command.RetrieveUpdateParamsCommand;
import com.epam.reportportal.extension.monday.command.connection.TestConnectionCommand;
import com.epam.reportportal.extension.monday.event.plugin.PluginLoadedEventListener;
import com.epam.reportportal.extension.monday.info.impl.PluginInfoProviderImpl;
import com.epam.reportportal.extension.monday.model.enums.MondayColumnType;
import com.epam.reportportal.extension.monday.service.column.converter.DefaultColumnConverter;
import com.epam.reportportal.extension.monday.service.column.converter.DelegatingColumnConverter;
import com.epam.reportportal.extension.monday.service.column.converter.IssueColumnConverter;
import com.epam.reportportal.extension.monday.service.column.converter.LinkColumnConverter;
import com.epam.reportportal.extension.monday.service.column.converter.StatusColumnConverter;
import com.epam.reportportal.extension.monday.service.issue.IssueDescriptionProvider;
import com.epam.reportportal.extension.monday.service.issue.converter.IssueParamsConverter;
import com.epam.reportportal.extension.monday.service.issue.log.sender.LogSenderProvider;
import com.epam.reportportal.extension.monday.utils.MemoizingSupplier;
import com.epam.reportportal.extension.util.RequestEntityConverter;
import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;
import org.jasypt.util.text.BasicTextEncryptor;
import org.pf4j.Extension;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ApplicationEventMulticaster;
import org.springframework.context.support.AbstractApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@Extension
public class MondayExtension implements ReportPortalExtensionPoint, DisposableBean {

  public static final String BINARY_DATA_PROPERTIES_FILE_ID = "binary-data.properties";
  private static final String MONDAY_GRAPHQL_URL = "https://api.monday.com/v2";
  private static final String MONDAY_UPLOAD_FILE_URL = "https://api.monday.com/v2/file";
  private static final String DOCUMENTATION_LINK_FIELD = "documentationLink";
  private static final String NAME_FIELD = "name";
  private static final String PLUGIN_NAME = "Monday";
  private static final String DOCUMENTATION_LINK = "https://reportportal.io/docs/plugins/Monday";
  private static final String PLUGIN_ID = "plugin-bts-monday";

  private final Supplier<Map<String, ExtensionCommand<?>>> pluginCommandMapping =
      new MemoizingSupplier<>(this::getIntegrationExtensionCommands);
  private final Supplier<Map<String, ExtensionCommand<?>>> commonPluginCommandMapping =
      new MemoizingSupplier<>(this::getCommonExtensionCommands);

  private final Supplier<JsonMapper> jsonMapperSupplier;

  private final String resourcesDir;

  private final Supplier<RequestEntityConverter> requestEntityConverterSupplier;
  private final IssueParamsConverter issueParamsConverter;
  private final IssueDescriptionProvider issueDescriptionProvider;
  private final Supplier<OkHttpClient> okHttpClientSupplier;
  private final Supplier<GraphQLExecutor> graphQLExecutor;
  private final Supplier<MondayClientProvider> mondayClientProvider;
  private final Supplier<LogSenderProvider> logSenderProviderSupplier;
  private final Supplier<ApplicationListener<PluginUploadedEvent>> pluginLoadedListenerSupplier;
  @Autowired
  private ApplicationContext applicationContext;
  @Autowired
  private IntegrationTypeRepository integrationTypeRepository;
  @Autowired
  private IntegrationRepository integrationRepository;
  @Autowired
  private TicketRepository ticketRepository;
  @Autowired
  private ProjectRepository projectRepository;
  @Autowired
  private ProjectUserRepository projectUserRepository;
  @Autowired
  private OrganizationRepository organizationRepository;
  @Autowired
  private OrganizationUserRepository organizationUserRepository;
  @Autowired
  private LogRepository logRepository;
  @Autowired
  private TestItemRepository testItemRepository;
  @Autowired
  private JsonMapper jsonMapper;
  @Autowired
  private BasicTextEncryptor textEncryptor;

  @Autowired
  @Qualifier("attachmentDataStoreService")
  private DataStoreService dataStoreService;

  @Autowired
  private BtsActivityPublisher btsActivityPublisher;

  public MondayExtension(Map<String, Object> initParams) {
    resourcesDir =
        IntegrationTypeProperties.RESOURCES_DIRECTORY.getValue(initParams).map(String::valueOf)
            .orElse("");
    jsonMapperSupplier = new MemoizingSupplier<>(() -> jsonMapper);

    pluginLoadedListenerSupplier = new MemoizingSupplier<>(() -> new PluginLoadedEventListener(
        PLUGIN_ID, integrationTypeRepository, integrationRepository,
        new PluginInfoProviderImpl(resourcesDir, BINARY_DATA_PROPERTIES_FILE_ID)
    ));

    requestEntityConverterSupplier =
        new MemoizingSupplier<>(() -> new RequestEntityConverter(jsonMapper));

    issueParamsConverter = getIssueParamsConverter();
    issueDescriptionProvider = new IssueDescriptionProvider();

    okHttpClientSupplier = new MemoizingSupplier<>(this::configureOkHttpClient);
    graphQLExecutor = new MemoizingSupplier<>(
        () -> new GraphQLExecutor(configureApolloClient(okHttpClientSupplier.get())));
    mondayClientProvider = new MemoizingSupplier<>(
        () -> new MondayClientProvider(MONDAY_UPLOAD_FILE_URL, okHttpClientSupplier.get(),
            textEncryptor, graphQLExecutor.get()
        ));
    logSenderProviderSupplier =
        new MemoizingSupplier<>(() -> new LogSenderProvider(dataStoreService));
  }

  private OkHttpClient configureOkHttpClient() {
    return new OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false).connectTimeout(5, TimeUnit.SECONDS)
        .connectionPool(new ConnectionPool(2, 5, TimeUnit.SECONDS)).build();
  }

  private ApolloClient configureApolloClient(OkHttpClient okHttpClient) {
    return new ApolloClient.Builder()
        .okHttpClient(okHttpClient)
        .serverUrl(MONDAY_GRAPHQL_URL).build();
  }

  private IssueParamsConverter getIssueParamsConverter() {
    return new IssueParamsConverter(getIssueColumnConverter());
  }

  private IssueColumnConverter getIssueColumnConverter() {
    return new DelegatingColumnConverter(
        getIssueColumnConverterMapping(), new DefaultColumnConverter());
  }

  private Map<MondayColumnType, IssueColumnConverter> getIssueColumnConverterMapping() {
    return Map.of(
        MondayColumnType.STATUS, new StatusColumnConverter(), MondayColumnType.LINK,
        new LinkColumnConverter()
    );
  }

  @Override
  public Map<String, ?> getPluginParams() {
    Map<String, Object> params = new HashMap<>();
    params.put(ALLOWED_COMMANDS, new ArrayList<>(pluginCommandMapping.get().keySet()));
    params.put(DOCUMENTATION_LINK_FIELD, DOCUMENTATION_LINK);
    params.put(NAME_FIELD, PLUGIN_NAME);
    params.put(COMMON_COMMANDS, new ArrayList<>(commonPluginCommandMapping.get().keySet()));
    return params;
  }

  // TODO: remove both overrides once service-api drops the deprecated abstract methods
  @Deprecated
  @Override
  public PluginCommand<?> getIntegrationCommand(String commandName) {
    return null;
  }

  @Deprecated
  @Override
  public CommonPluginCommand<?> getCommonCommand(String commandName) {
    return null;
  }

  @Override
  public IntegrationGroupEnum getIntegrationGroup() {
    return IntegrationGroupEnum.BTS;
  }

  @PostConstruct
  public void createIntegration() {
    initListeners();
  }

  private void initListeners() {
    ApplicationEventMulticaster applicationEventMulticaster = applicationContext.getBean(
        AbstractApplicationContext.APPLICATION_EVENT_MULTICASTER_BEAN_NAME,
        ApplicationEventMulticaster.class
    );
    applicationEventMulticaster.addApplicationListener(pluginLoadedListenerSupplier.get());
  }

  @Override
  public void destroy() {
    removeListeners();
    graphQLExecutor.get().close();
  }

  private void removeListeners() {
    ApplicationEventMulticaster applicationEventMulticaster = applicationContext.getBean(
        AbstractApplicationContext.APPLICATION_EVENT_MULTICASTER_BEAN_NAME,
        ApplicationEventMulticaster.class
    );
    applicationEventMulticaster.removeApplicationListener(pluginLoadedListenerSupplier.get());
  }

  @Override
  public Map<String, ExtensionCommand<?>> getCommonExtensionCommands() {
    List<ExtensionCommand<?>> commands = new ArrayList<>();
    commands.add(new RetrieveCreationParamsCommand(projectRepository, organizationUserRepository,
        organizationRepository, projectUserRepository));
    commands.add(new RetrieveUpdateParamsCommand(projectRepository, organizationUserRepository,
        organizationRepository, projectUserRepository));
    commands.add(
        new GetIssueCommand(mondayClientProvider.get(), ticketRepository, integrationRepository, projectRepository,
            organizationUserRepository, organizationRepository, projectUserRepository));
    return commands.stream().collect(Collectors.toMap(NamedPluginCommand::getName, it -> it));
  }

  @Override
  public Map<String, ExtensionCommand<?>> getIntegrationExtensionCommands() {
    List<ExtensionCommand<?>> commands = new ArrayList<>();
    commands.add(new TestConnectionCommand(mondayClientProvider.get(), projectRepository, organizationUserRepository,
        organizationRepository, projectUserRepository));
    commands.add(new GetIssueTypesCommand(projectRepository, organizationUserRepository, organizationRepository,
        projectUserRepository));
    commands.add(
        new GetIssueFieldsCommand(projectRepository, mondayClientProvider.get(), jsonMapperSupplier.get(),
            organizationUserRepository, organizationRepository, projectUserRepository));
    commands.add(
        new PostTicketCommand(projectRepository, requestEntityConverterSupplier.get(), mondayClientProvider.get(),
            issueParamsConverter, issueDescriptionProvider, logSenderProviderSupplier.get(),
            jsonMapperSupplier.get(), testItemRepository, logRepository, organizationUserRepository,
            organizationRepository, projectUserRepository, btsActivityPublisher
        ));
    return commands.stream().collect(Collectors.toMap(NamedPluginCommand::getName, it -> it));

  }
}
