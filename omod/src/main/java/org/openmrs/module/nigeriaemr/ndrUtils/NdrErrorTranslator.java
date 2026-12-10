package org.openmrs.module.nigeriaemr.ndrUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rewrites a raw XML-schema (Xerces) validation message into something a records officer or M&E
 * officer can act on without reading the NDR XSD.
 * <p>
 * The raw messages name XSD particles and rule codes, e.g.
 * 
 * <pre>
 * cvc-complex-type.2.4.a: Invalid content was found starting with element 'PrescribedRegimenTypeCode'.
 * One of '{"":RegimenSubstitution, "":RegimenSwitch, "":DSDModelFacility, "":EAC, "":PrescribedRegimen}' is expected.
 * </pre>
 * which becomes
 * 
 * <pre>
 * Required field "Prescribed Regimen (ARV drug combination)" is missing from this
 * Pharmacy - Regimen (ART refill) record.
 * </pre>
 */
public final class NdrErrorTranslator {
	
	private NdrErrorTranslator() {
	}
	
	//---- shapes of the raw messages we know how to rewrite --------------------------------------
	
	private static final Pattern RULE_CODE = Pattern.compile("^(cvc-[\\w.\\-]+):\\s*(.*)$", Pattern.DOTALL);
	
	private static final Pattern EXPECTED = Pattern.compile("One of '\\{(.*?)\\}' is expected");
	
	private static final Pattern FOUND = Pattern.compile("starting with element '([^']+)'");
	
	private static final Pattern INCOMPLETE = Pattern.compile("The content of element '([^']+)' is not complete");
	
	private static final Pattern ENUMERATION = Pattern
	        .compile("Value '([^']*)' is not facet-valid with respect to enumeration '\\[(.*?)\\]'");
	
	private static final Pattern LENGTH = Pattern
	        .compile("Value '([^']*)' with length = '(\\d+)' is not facet-valid with respect to (maxLength|minLength) '(\\d+)'");
	
	private static final Pattern FACET = Pattern
	        .compile("Value '([^']*)' is not facet-valid with respect to (pattern|minInclusive|maxInclusive|minExclusive|maxExclusive) '([^']*)'");
	
	//Xerces reports this one with and without a leading "Value"
	private static final Pattern DATATYPE = Pattern.compile("(?:Value )?'([^']*)' is not a valid value for '([^']+)'");
	
	private static final Pattern BAD_ELEMENT_VALUE = Pattern
	        .compile("The value '([^']*)' of element '([^']+)' is not valid");
	
	private static final Pattern TEXT_IN_COMPLEX = Pattern.compile("Element '([^']+)' cannot have character \\[children\\]");
	
	/**
	 * States the violation in plain language.
	 * 
	 * @param rawMessage the message as Xerces reported it, rule code included
	 * @param elementPath slash-separated path of the element the error was reported on, e.g.
	 *            IndividualReport/Condition/Regimen/PrescribedRegimenTypeCode
	 */
	public static String translate(String rawMessage, String elementPath) {
		String body = rawMessage == null ? "" : rawMessage.trim();
		String code = "";
		Matcher ruleCode = RULE_CODE.matcher(body);
		if (ruleCode.matches()) {
			code = ruleCode.group(1);
			body = ruleCode.group(2).trim();
		}
		
		String section = sectionLabel(elementPath);
		String element = lastSegment(elementPath);
		String field = fieldLabel(element);
		
		//a required field was skipped: the record ended, or the next element came too early
		Matcher incomplete = INCOMPLETE.matcher(body);
		boolean isIncomplete = incomplete.find();
		Matcher expected = EXPECTED.matcher(body);
		if (expected.find()) {
			String missing = fieldLabel(requiredFrom(expected.group(1)));
			if (isIncomplete || code.startsWith("cvc-complex-type.2.4.b")) {
				//name the group that is incomplete, so a generic child such as "Code" has context
				String owner = isIncomplete ? stripNamespace(incomplete.group(1)) : element;
				String where = isSectionName(owner) ? "This " + section + " record" : "\"" + fieldLabel(owner)
				        + "\" in this " + section + " record";
				return where + " is incomplete: the required field \"" + missing + "\" was not supplied.";
			}
			Matcher found = FOUND.matcher(body);
			String before = found.find() ? fieldLabel(stripNamespace(found.group(1))) : field;
			return "Required field \"" + missing + "\" is missing from this " + section
			        + " record. NDR expects it before \"" + before + "\".";
		}
		
		//an element NDR does not allow at this point
		if (code.startsWith("cvc-complex-type.2.4.d")) {
			Matcher found = FOUND.matcher(body);
			String extra = found.find() ? fieldLabel(stripNamespace(found.group(1))) : field;
			return "The field \"" + extra + "\" is not allowed at this point in a " + section + " record.";
		}
		
		//a coded value outside the list NDR accepts
		Matcher enumeration = ENUMERATION.matcher(body);
		if (enumeration.find()) {
			return "\"" + field + "\" was sent as \"" + enumeration.group(1)
			        + "\", which is not a value NDR accepts. Allowed values: " + tidyList(enumeration.group(2)) + ".";
		}
		
		//too long / too short
		Matcher length = LENGTH.matcher(body);
		if (length.find()) {
			boolean max = "maxLength".equals(length.group(3));
			return "\"" + field + "\" was sent as \"" + length.group(1) + "\", which is " + length.group(2)
			        + " characters long. NDR allows " + (max ? "at most " : "at least ") + length.group(4) + ".";
		}
		
		//format and range facets
		Matcher facet = FACET.matcher(body);
		if (facet.find()) {
			String value = facet.group(1);
			String kind = facet.group(2);
			String limit = facet.group(3);
			if ("pattern".equals(kind)) {
				return "\"" + field + "\" was sent as \"" + value + "\", which is not in the format NDR requires "
				        + "(dates must be real dates in YYYY-MM-DD form and codes must have no extra spaces).";
			}
			boolean low = kind.startsWith("min");
			return "\"" + field + "\" was sent as \"" + value + "\", which is " + (low ? "below" : "above") + " the "
			        + (low ? "earliest" : "latest") + " value NDR accepts for this field (" + limit + ").";
		}
		
		//wrong data type, most often a malformed or empty date
		Matcher datatype = DATATYPE.matcher(body);
		if (datatype.find()) {
			return "\"" + field + "\" was sent as \"" + datatype.group(1) + "\", which is not "
			        + describeType(datatype.group(2)) + ".";
		}
		
		//a field the generator filled with plain text where NDR expects a structured value
		Matcher text = TEXT_IN_COMPLEX.matcher(body);
		if (text.find()) {
			return "\"" + fieldLabel(stripNamespace(text.group(1)))
			        + "\" was written as a plain value, but NDR expects it to hold a coded sub-field.";
		}
		
		//generic "value of element is not valid", usually paired with one of the messages above
		Matcher badValue = BAD_ELEMENT_VALUE.matcher(body);
		if (badValue.find()) {
			return "\"" + fieldLabel(stripNamespace(badValue.group(2))) + "\" was sent as \"" + badValue.group(1)
			        + "\", which NDR does not accept.";
		}
		
		//nothing matched: still give the field and section, and keep the original wording
		return element.isEmpty() ? body : "\"" + field + "\" in this " + section + " record: " + body;
	}
	
	/**
	 * The required element among the particles Xerces listed as acceptable. The list is in schema
	 * order and the optional elements of a sequence always precede the required one that stopped
	 * validation, so the last entry is the field that is actually missing.
	 * <p>
	 * This holds because the XML being validated is always marshalled from the JAXB model, so its
	 * elements are in schema order and no unknown element can appear. A hand-edited file with
	 * elements out of order can report the same rule for a different reason.
	 */
	private static String requiredFrom(String particles) {
		String[] parts = particles.split(",");
		return stripNamespace(parts[parts.length - 1].trim());
	}
	
	private static String stripNamespace(String particle) {
		String name = particle.trim();
		if (name.startsWith("{") && name.endsWith("}")) {
			name = name.substring(1, name.length() - 1).trim();
		}
		int colon = name.lastIndexOf(':');
		if (colon >= 0) {
			name = name.substring(colon + 1);
		}
		return name.replace("\"", "").trim();
	}
	
	private static String tidyList(String list) {
		List<String> values = new ArrayList<String>();
		for (String value : list.split(",")) {
			String tidy = value.trim();
			if (!tidy.isEmpty()) {
				values.add(tidy);
			}
		}
		return join(values);
	}
	
	private static String describeType(String type) {
		String name = stripNamespace(type).toLowerCase();
		if (name.contains("date") && name.contains("time")) {
			return "a valid date and time (expected YYYY-MM-DDThh:mm:ss)";
		}
		if (name.contains("date")) {
			return "a valid date (expected YYYY-MM-DD)";
		}
		if (name.contains("int") || name.contains("long") || name.contains("short")) {
			return "a whole number";
		}
		if (name.contains("decimal") || name.contains("double") || name.contains("float")) {
			return "a number";
		}
		if (name.contains("boolean")) {
			return "a true/false value";
		}
		return "a valid " + name + " value";
	}
	
	/**
	 * True for the follow-up messages Xerces raises for a value it has already complained about
	 * ("The value 'x' of element 'y' is not valid"). They add nothing once the specific message has
	 * been translated, so callers drop them when a specific one is present for the same element.
	 */
	public static boolean isGenericFollowUp(String rawMessage) {
		if (rawMessage == null) {
			return false;
		}
		String trimmed = rawMessage.trim();
		return trimmed.startsWith("cvc-type.3.1.3") || trimmed.startsWith("cvc-complex-type.2.3:");
	}
	
	//---- naming ---------------------------------------------------------------------------------
	
	private static final Map<String, String> FIELD_LABELS = new LinkedHashMap<String, String>();
	
	static {
		FIELD_LABELS.put("PrescribedRegimen", "Prescribed Regimen (ARV drug combination)");
		FIELD_LABELS.put("PrescribedRegimenTypeCode", "Regimen Type (ART, OI, TB, etc.)");
		FIELD_LABELS.put("PrescribedRegimenLineCode", "Regimen Line");
		FIELD_LABELS.put("PrescribedRegimenDuration", "Regimen Duration (days dispensed)");
		FIELD_LABELS.put("PrescribedRegimenDispensedDate", "Date Drugs Dispensed");
		FIELD_LABELS.put("Refil", "Refill");
		FIELD_LABELS.put("VisitID", "Visit ID");
		FIELD_LABELS.put("DSDModelFacility", "DSD Model (Facility)");
		FIELD_LABELS.put("DifferentiatedServiceDelivery", "Differentiated Service Delivery (DSD) Model");
		FIELD_LABELS.put("MultiMonthDispensing", "Multi-Month Dispensing (MMD)");
		FIELD_LABELS.put("EAC", "Enhanced Adherence Counselling session");
		FIELD_LABELS.put("PatientIdentifier", "Patient (Hospital) Number");
		FIELD_LABELS.put("PatientDeceasedDate", "Date of Death");
		FIELD_LABELS.put("DateofTermination", "Date of Termination");
		FIELD_LABELS.put("ReasonforTermination", "Reason for Termination");
	}
	
	/**
	 * A field name a user can recognise, e.g. PrescribedRegimenDuration ->
	 * "Regimen Duration (days dispensed)".
	 */
	public static String fieldLabel(String elementName) {
		if (elementName == null || elementName.isEmpty()) {
			return "this field";
		}
		String known = FIELD_LABELS.get(elementName);
		return known != null ? known : splitCamelCase(elementName);
	}
	
	//element name as it appears in the NDR XSD, and the section name to show the user
	private static final String[][] SECTIONS = { { "Regimen", "Pharmacy - Regimen (ART refill)" },
	        { "LaboratoryReport", "Laboratory - test result" }, { "EAC", "Enhanced Adherence Counselling" },
	        { "Encounters", "Clinical visit" }, { "HIVEncounter", "Clinical visit" },
	        { "HIVQuestions", "HIV care & treatment summary" }, { "CommonQuestions", "Patient care summary" },
	        { "PatientDemographics", "Patient demographics" }, { "PatientAddress", "Patient address" },
	        { "Mortality", "Termination / mortality" }, { "HIVTestingReport", "HIV testing (HTS)" }, { "PMTCT", "PMTCT" },
	        { "PMTCTRegister", "PMTCT register" }, { "MotherInfantPairVisit", "Mother-infant pair visit" },
	        { "DeliveryChildrenDetails", "Delivery / children details" },
	        { "InfantCohortRegistration", "Infant cohort registration" }, { "TB", "Tuberculosis" },
	        { "Recency", "Recency testing" }, { "ViralHepatitis", "Viral hepatitis" }, { "STIEntry", "STI" },
	        { "PrEP_PEP", "PrEP / PEP" }, { "Condition", "Patient condition" } };
	
	/** A section name a user can recognise, taken from the element path. */
	public static String sectionLabel(String elementPath) {
		if (elementPath != null && !elementPath.isEmpty()) {
			String[] segments = elementPath.split("/");
			//walk from the element upwards so the most specific section wins
			for (int i = segments.length - 1; i >= 0; i--) {
				for (String[] section : SECTIONS) {
					if (section[0].equals(segments[i])) {
						return section[1];
					}
				}
			}
			if (segments.length > 1) {
				return splitCamelCase(segments[segments.length - 2]);
			}
		}
		return "record";
	}
	
	private static boolean isSectionName(String elementName) {
		for (String[] section : SECTIONS) {
			if (section[0].equals(elementName)) {
				return true;
			}
		}
		return false;
	}
	
	private static String lastSegment(String elementPath) {
		if (elementPath == null || elementPath.isEmpty()) {
			return "";
		}
		String[] segments = elementPath.split("/");
		return segments[segments.length - 1];
	}
	
	/**
	 * PrescribedRegimenTypeCode -> "Prescribed Regimen Type Code", HIVQuestions -> "HIV Questions".
	 */
	static String splitCamelCase(String name) {
		StringBuilder label = new StringBuilder();
		for (int i = 0; i < name.length(); i++) {
			char current = name.charAt(i);
			if (i > 0 && Character.isUpperCase(current)) {
				char previous = name.charAt(i - 1);
				boolean endOfWord = !Character.isUpperCase(previous);
				boolean endOfAcronym = Character.isUpperCase(previous) && i + 1 < name.length()
				        && Character.isLowerCase(name.charAt(i + 1));
				if ((endOfWord || endOfAcronym) && label.charAt(label.length() - 1) != ' ') {
					label.append(' ');
				}
			}
			label.append(current);
		}
		return label.toString();
	}
	
	private static String join(List<String> values) {
		StringBuilder joined = new StringBuilder();
		for (String value : values) {
			if (joined.length() > 0) {
				joined.append(", ");
			}
			joined.append(value);
		}
		return joined.toString();
	}
}
