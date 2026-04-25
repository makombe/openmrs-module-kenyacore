/**
 * The contents of this file are subject to the OpenMRS Public License
 * Version 1.0 (the "License"); you may not use this file except in
 * compliance with the License. You may obtain a copy of the License at
 * http://license.openmrs.org
 *
 * Software distributed under the License is distributed on an "AS IS"
 * basis, WITHOUT WARRANTY OF ANY KIND, either express or implied. See the
 * License for the specific language governing rights and limitations
 * under the License.
 *
 * Copyright (C) OpenMRS, LLC.  All Rights Reserved.
 */

package org.openmrs.module.kenyacore.report;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.openmrs.Program;
import org.openmrs.api.context.Context;
import org.openmrs.module.appframework.domain.AppDescriptor;
import org.openmrs.module.kenyacore.ContentManager;
import org.openmrs.module.kenyacore.program.ProgramDescriptor;
import org.openmrs.module.kenyacore.program.ProgramManager;
import org.openmrs.module.kenyacore.report.builder.Builds;
import org.openmrs.module.kenyacore.report.builder.CalculationReportBuilder;
import org.openmrs.module.kenyacore.report.builder.ReportBuilder;
import org.openmrs.module.reporting.report.definition.ReportDefinition;
import org.openmrs.module.reporting.report.definition.service.ReportDefinitionService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Report manager
 */

@Component
public class ReportManager implements ContentManager {

	protected static final Log log = LogFactory.getLog(ReportManager.class);

	private Map<String, ReportDescriptor> reports = new LinkedHashMap<String, ReportDescriptor>();
	private List<ReportDescriptor> commonReports = new ArrayList<ReportDescriptor>();
	private Map<String, ReportBuilder> builders = new HashMap<String, ReportBuilder>();
	private List<ReportDescriptor> cohortAnalysisReports = new ArrayList<ReportDescriptor>();
	private List<ReportDescriptor> ehrReports = new ArrayList<ReportDescriptor>();

	@Autowired
	private ProgramManager programManager;

	@Autowired
	@Qualifier("kenyacore.genericCalcReportBuilder")
	private CalculationReportBuilder calculationReportBuilder;

	// Injected — handles each save in its own REQUIRES_NEW transaction so that
	// a single save failure cannot poison the outer transaction
	@Autowired
	@Qualifier("kenyacore.reportDefinitionSaver")
	private ReportDefinitionSaver reportDefinitionSaver;

	@Override
	public int getPriority() {
		return 80;
	}

	@Override
	public synchronized void refresh() {
		reports.clear();
		commonReports.clear();
		cohortAnalysisReports.clear();
		ehrReports.clear();
		builders.clear();

		// Register report descriptors
		for (ReportDescriptor descriptor : Context.getRegisteredComponents(ReportDescriptor.class)) {
			if (reports.containsKey(descriptor.getTargetUuid())) {
				throw new RuntimeException("Report " + descriptor.getTargetUuid() + " already registered");
			}
			reports.put(descriptor.getTargetUuid(), descriptor);
			log.debug("Registered report descriptor: " + descriptor.getId());
		}

		// Register report configurations
		for (ReportConfiguration configuration : Context.getRegisteredComponents(ReportConfiguration.class)) {
			if (configuration.getCommonReports() != null) {
				commonReports.addAll(configuration.getCommonReports());
			}
			if (configuration.getCohortAnalysis() != null) {
				cohortAnalysisReports.addAll(configuration.getCohortAnalysis());
			}
			if (configuration.getEhrReports() != null) {
				ehrReports.addAll(configuration.getEhrReports());
			}
			if (configuration.getProgramReports() != null) {
				Map<ProgramDescriptor, Set<ReportDescriptor>> programReports = configuration.getProgramReports();
				for (ProgramDescriptor programDescriptor : programReports.keySet()) {
					for (ReportDescriptor report : programReports.get(programDescriptor)) {
						programDescriptor.addReport(report);
					}
				}
			}
		}

		// Register builders
		for (ReportBuilder builder : Context.getRegisteredComponents(ReportBuilder.class)) {
			Builds builds = builder.getClass().getAnnotation(Builds.class);
			if (builds != null) {
				for (String reportId : builds.value()) {
					builders.put(reportId, builder);
				}
			}
		}

		// Purge stale definitions in its own independent transaction.
		// REQUIRES_NEW ensures the DELETE commits before any saveDefinition() runs,
		// eliminating duplicate key violations.
		reportDefinitionSaver.purgeAllReportDefinitions();

		// Build and save each report definition independently.
		// Each save runs in its own REQUIRES_NEW transaction via ReportDefinitionSaver,
		// so a failure in one report cannot mark the outer transaction as rollback-only
		// and cannot affect subsequent reports.
		for (ReportDescriptor report : getAllReportDescriptors()) {
			ReportBuilder builder = getReportBuilder(report);

			if (builder != null) {
				try {
					ReportDefinition definition = builder.build(report);
					definition.setUuid(report.getTargetUuid());
					boolean saved = reportDefinitionSaver.saveDefinition(definition);
					if (saved) {
						log.debug("Successfully saved definition for report: " + report.getId());
					} else {
						log.warn("Definition for report: " + report.getId()
								+ " was not saved. It will be built on demand when accessed.");
					}
				} catch (Exception e) {
					// builder.build() itself failed (not saveDefinition)
					log.error("Failed to build definition for report: " + report.getId()
							+ ". It will be built on demand when accessed.", e);
				}
			} else {
				ReportDefinition existingDefinition = getReportDefinitionStub(report.getTargetUuid());
				if (existingDefinition == null) {
					throw new RuntimeException(
							"Report " + report.getId() + " has no builder or existing definition");
				}
				log.debug("No builder for report: " + report.getId()
						+ " — using existing definition from DB.");
			}
		}
	}

	public ReportDescriptor getReportDescriptor(ReportDefinition definition) {
		if (definition == null)
			return null;
		return reports.get(definition.getUuid());
	}

	public ReportDescriptor getReportDescriptorByUuid(String uuid) {
		if (uuid == null)
			return null;
		return reports.get(uuid);
	}

	public ReportDefinition buildReportDefinition(ReportDescriptor report) {
		if (report == null)
			return null;
		ReportBuilder builder = getReportBuilder(report);
		if (builder != null) {
			ReportDefinition definition = builder.build(report);
			definition.setUuid(report.getTargetUuid());
			return definition;
		}
		return null;
	}

	public List<ReportDescriptor> getAllReportDescriptors() {
		return new ArrayList<ReportDescriptor>(reports.values());
	}

	public List<ReportDescriptor> getCommonReports(AppDescriptor app) {
		return filterReports(commonReports, app);
	}

	public List<ReportDescriptor> getCohortAnalysisReports(AppDescriptor app) {
		return filterReports(cohortAnalysisReports, app);
	}

	public List<ReportDescriptor> getEhrReports(AppDescriptor app) {
		return filterReports(ehrReports, app);
	}

	public List<ReportDescriptor> getProgramReports(AppDescriptor app, Program program) {
		ProgramDescriptor programDescriptor = programManager.getProgramDescriptor(program);
		if (programDescriptor.getReports() != null) {
			return filterReports(programDescriptor.getReports(), app);
		}
		return Collections.emptyList();
	}

	protected ReportBuilder getReportBuilder(ReportDescriptor report) {
		ReportBuilder builder = builders.get(report.getId());
		if (builder == null && report instanceof CalculationReportDescriptor) {
			builder = calculationReportBuilder;
		}
		return builder;
	}

	protected List<ReportDescriptor> filterReports(Collection<ReportDescriptor> descriptors, AppDescriptor app) {
		List<ReportDescriptor> filtered = new ArrayList<ReportDescriptor>();
		for (ReportDescriptor descriptor : descriptors) {
			if (app != null && descriptor.getApps() != null && !descriptor.getApps().contains(app)) {
				continue;
			}
			filtered.add(descriptor);
		}
		return filtered;
	}

	protected ReportDefinition getReportDefinitionStub(String uuid) {
		if (uuid == null)
			return null;
		String query = "SELECT serialized_object_id, uuid FROM serialized_object WHERE uuid = '" + uuid + "'";
		List<List<Object>> result = Context.getAdministrationService().executeSQL(query, true);
		if (result.size() > 0) {
			ReportDefinition rd = new ReportDefinition();
			rd.setId((Integer) result.get(0).get(0));
			rd.setUuid((String) result.get(0).get(1));
			return rd;
		}
		return null;
	}
}