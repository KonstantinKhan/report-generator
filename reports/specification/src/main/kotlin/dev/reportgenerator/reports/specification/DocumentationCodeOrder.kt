package dev.reportgenerator.reports.specification

/** Priority of the «Код документа» attribute in the ordinary specification. */
internal object DocumentationCodeOrder {
    private val rules = """
        МД,ЧД,ЭСБ,СБ,ВО,ТЧ,ГЧ,МЭ,МЧ,УЧ
        Э1,Э2,Э3,Э4,Э5,Э6,Э7,Э0,Г1,Г2,Г3,Г4,Г5,Г6,Г7,Г0
        П1,П2,П3,П4,П5,П6,П7,П0,Х1,Х2,Х3,Х4,Х5,Х6,Х7,Х0
        К1,К2,К3,К4,К5,К6,К7,К0,В1,В2,В3,В4,В5,В6,В7,В0
        Л1,Л2,Л3,Л4,Л5,Л6,Л7,Л0,Р1,Р2,Р3,Р4,Р5,Р6,Р7,Р0
        Е1,Е2,Е3,Е4,Е5,Е6,Е7,Е0,С1,С2,С3,С4,С5,С6,С7,С0
        ТЭ1,ТЭ2,ТЭ3,ТЭ4,ТЭ5,ТЭ6,ТЭ7,ТЭ0,ТГ1,ТГ2,ТГ3,ТГ4,ТГ5,ТГ6,ТГ7,ТГ0
        ТП1,ТП2,ТП3,ТП4,ТП5,ТП6,ТП7,ТП0,ТХ1,ТХ2,ТХ3,ТХ4,ТХ5,ТХ6,ТХ7,ТХ0
        ТК1,ТК2,ТК3,ТК4,ТК5,ТК6,ТК7,ТК0,ТВ1,ТВ2,ТВ3,ТВ4,ТВ5,ТВ6,ТВ7,ТВ0
        ТЛ1,ТЛ2,ТЛ3,ТЛ4,ТЛ5,ТЛ6,ТЛ7,ТЛ0,ТР1,ТР2,ТР3,ТР4,ТР5,ТР6,ТР7,ТР0
        ТЕ1,ТЕ2,ТЕ3,ТЕ4,ТЕ5,ТЕ6,ТЕ7,ТЕ0,ТС1,ТС2,ТС3,ТС4,ТС5,ТС6,ТС7,ТС0
        ВС,ВД,ВП,ВИ,ДП,ПТ,ЭП,ТП,ПЗ,ТУ,ПМ,ТБ,РР,КЭ,МК,КТП,КТТП,ОК,КТО,КТИ,КК,ТНК
        КРИ,КН,ВТМ,ВО,ВОБ,ВМ,ВСН,ВУН,ТВ,ВП,ВСИ,ВОП,ВТП,ВТО,ВДО,ВД,ВСТ,ВТД,ВДП
        И*
        И1,ДЭИ,РДИ,ДВ,ДВЭ,ДРВ,ДК,ДКЭ,ДРК,ДДЭ,ДНЭ,ДРН,ДПЭ,ДРП,ДН,ДМЭ,ДТ,ДЦ,ДЦЭ,ДРЦ,ДА,ДАЭ,ДРА
        ПФ
        РЭ,ИМ,ФО,ПС,ЭТ,КДС,НЗЧ,НМ,ЗИ,УП
        РК,РС,УК,УС,ЗК,ЗС,МК,МС,ЗИК,ЗИС
        КУ,*
    """.trimIndent().split(',', '\n')

    private val exact = buildMap {
        rules.forEachIndexed { index, rule ->
            if ('*' !in rule) putIfAbsent(rule, index)
        }
    }

    private val masks = rules.mapIndexedNotNull { index, rule ->
        if ('*' !in rule) null else
            index to rule.split('*').joinToString(".*", transform = Regex::escape).toRegex(RegexOption.DOT_MATCHES_ALL)
    }

    // Exact codes beat masks, but each row takes the priority of its own matched rule.
    fun rank(code: String?): Int {
        if (code == null) return rules.lastIndex
        return exact[code] ?: masks.firstOrNull { (_, mask) -> mask.matches(code) }?.first ?: rules.lastIndex
    }
}
