package com.chaveiro.api;

import com.chaveiro.model.Conta;
import com.chaveiro.service.AvisoService;
import com.chaveiro.service.PagamentoService;
import com.chaveiro.model.Pagamento;
import com.chaveiro.service.ContaService;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Agregacoes para o painel de Graficos (dados reais do SQLite) e alertas de
 * vencimento do Menu: TODAS as atrasadas ainda nao pagas (antes so ate 15 dias, regra do VBA:
 * em 2026-12-11 uma conta de 25/11 sumiu do aviso no 16o dia sem ter sido paga) e a vencer de 0 a 10.
 */
@RestController
@RequestMapping("/api")
public class DashboardController {

    public record CategoriaTotal(String categoria, long totalCentavos) {}
    public record MesTotal(String mes, long totalPagoCentavos, long totalPendenteCentavos) {}
    public record FornecedorTotal(String nomeEmpresa, long totalCentavos, int quantidade) {}
    public record Resumo(
            long totalPagoCentavos,
            long totalPendenteCentavos,
            long vencidasCentavos,
            long aVencerCentavos,
            List<CategoriaTotal> porCategoria,
            List<MesTotal> porMes,
            int quantidadePagas,
            int quantidadePendentes,
            List<FornecedorTotal> maioresFornecedores,
            /** as contas que formam o TOTAL EM ATRASO (para conferir na tela), mais antigas primeiro */
            List<Alerta> atrasadas
    ) {}
    /** Conta pendente na janela de alerta do VBA (VerificarVencimentosAoAbrir). */
    public record Alerta(long id, String nomeEmpresa, LocalDate vencimento,
                         java.math.BigDecimal valor, int dias,
                         boolean boletoNaPasta, String pagadorResponsavel) {}
    /** Recado do quadro de avisos vigente hoje (BuscarAvisosExtras do VBA). */
    public record AvisoDoDia(long id, String titulo, String mensagem) {}
    public record Alertas(LocalDate hoje, List<Alerta> atrasados, List<Alerta> aVencer,
                          int avisosAtivos, List<AvisoDoDia> avisosHoje) {}

    private final ContaService contas;
    private final AvisoService avisos;
    private final PagamentoService pagamentos;

    public DashboardController(ContaService contas, AvisoService avisos, PagamentoService pagamentos) {
        this.contas = contas;
        this.avisos = avisos;
        this.pagamentos = pagamentos;
    }

    @GetMapping("/dashboard/resumo")
    public Resumo resumo(@RequestParam(required = false) String de,
                         @RequestParam(required = false) String ate) {
        LocalDate inicio = de == null || de.isBlank() ? YearMonth.now().atDay(1) : LocalDate.parse(de);
        LocalDate fim = ate == null || ate.isBlank() ? YearMonth.now().atEndOfMonth() : LocalDate.parse(ate);
        LocalDate hoje = LocalDate.now();

        long pago = 0;
        long pendente = 0;
        long vencidas = 0;
        long aVencer = 0;
        Map<String, Long> porCategoria = new LinkedHashMap<>();
        Map<String, long[]> porMes = new LinkedHashMap<>();          // [pago, pendente]
        Map<String, long[]> porFornecedor = new LinkedHashMap<>();   // [total, quantidade]
        int quantidadePagas = 0;
        int quantidadePendentes = 0;
        List<Alerta> atrasadas = new ArrayList<>();

        // PAGO = o que saiu do caixa de verdade (pedido do usuario, 2026-12-16): o VALOR PAGO de cada
        // pagamento (com juros/desconto), no mes da DATA DO PAGAMENTO. Assim bate com a tela PAGOS.
        // (antes era o valor do boleto das contas pagas com VENCIMENTO no periodo: dava outro total)
        for (Pagamento p : pagamentos.listar()) {
            if (p.dataPagamento() == null || p.dataPagamento().isBefore(inicio) || p.dataPagamento().isAfter(fim)) {
                continue;
            }
            long valor = p.valorPago().movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValue();
            pago += valor;
            porMes.computeIfAbsent(p.dataPagamento().toString().substring(0, 7), m -> new long[2])[0] += valor;
            quantidadePagas++;
        }

        for (Conta conta : contas.listar(null)) {
            boolean noPeriodo = !conta.vencimento().isBefore(inicio) && !conta.vencimento().isAfter(fim);
            if (!noPeriodo) {
                continue;
            }
            String mes = conta.vencimento().toString().substring(0, 7);
            long[] doMes = porMes.computeIfAbsent(mes, m -> new long[2]);
            long[] doFornecedor = porFornecedor.computeIfAbsent(conta.nomeEmpresa().trim().toUpperCase(), n -> new long[2]);
            doFornecedor[0] += centavos(conta);
            doFornecedor[1]++;
            if ("PENDENTE".equals(conta.status())) {
                pendente += centavos(conta);
                doMes[1] += centavos(conta);
                quantidadePendentes++;
                if (conta.vencimento().isBefore(hoje)) {
                    vencidas += centavos(conta);
                    atrasadas.add(new Alerta(conta.id(), conta.nomeEmpresa(), conta.vencimento(), conta.valor(),
                            (int) java.time.temporal.ChronoUnit.DAYS.between(hoje, conta.vencimento()),
                            conta.boletoNaPasta(), conta.pagadorResponsavel()));
                } else {
                    aVencer += centavos(conta);
                }
            }
            if (conta.categoria() != null) {
                porCategoria.merge(conta.categoria(), centavos(conta), Long::sum);
            }
        }

        List<CategoriaTotal> categorias = new ArrayList<>();
        porCategoria.forEach((nome, total) -> categorias.add(new CategoriaTotal(nome, total)));
        categorias.sort(Comparator.comparingLong(CategoriaTotal::totalCentavos).reversed());
        List<MesTotal> meses = new ArrayList<>();
        porMes.forEach((mes, totais) -> meses.add(new MesTotal(mes, totais[0], totais[1])));
        meses.sort(Comparator.comparing(MesTotal::mes));
        List<FornecedorTotal> fornecedores = new ArrayList<>();
        porFornecedor.forEach((nome, totais) -> fornecedores.add(new FornecedorTotal(nome, totais[0], (int) totais[1])));
        fornecedores.sort(Comparator.comparingLong(FornecedorTotal::totalCentavos).reversed());

        atrasadas.sort(Comparator.comparing(Alerta::vencimento));
        return new Resumo(pago, pendente, vencidas, aVencer, categorias, meses,
                quantidadePagas, quantidadePendentes, fornecedores.stream().limit(5).toList(), atrasadas);
    }

    @GetMapping("/contas/alertas")
    public Alertas alertas() {
        LocalDate hoje = LocalDate.now();
        List<Alerta> atrasados = new ArrayList<>();
        List<Alerta> aVencer = new ArrayList<>();
        for (Conta conta : contas.listar("PENDENTE")) {
            int dias = (int) java.time.temporal.ChronoUnit.DAYS.between(hoje, conta.vencimento());
            Alerta alerta = new Alerta(conta.id(), conta.nomeEmpresa(), conta.vencimento(), conta.valor(), dias,
                    conta.boletoNaPasta(), conta.pagadorResponsavel());
            if (dias < 0) { // atrasada e PENDENTE: aparece ate ser paga, sem limite de dias
                atrasados.add(alerta);
            } else if (dias >= 0 && dias <= 10) {
                aVencer.add(alerta);
            }
        }
        // mais atrasados primeiro; a vencer do mais proximo ao mais distante
        atrasados.sort(Comparator.comparing(Alerta::vencimento));
        aVencer.sort(Comparator.comparing(Alerta::vencimento));
        List<AvisoDoDia> avisosHoje = avisos.listar().stream()
                .filter(a -> AvisoService.ativoEm(a, hoje))
                .map(a -> new AvisoDoDia(a.id(), a.titulo(), a.mensagem()))
                .toList();
        return new Alertas(hoje, atrasados, aVencer, avisosHoje.size(), avisosHoje);
    }

    private static long centavos(Conta conta) {
        return conta.valor().movePointRight(2).longValueExact();
    }
}
