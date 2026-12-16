/*
 * DpSwitches.h
 *
 *  Created on: 15 de mai. de 2024
 *      Author: jfvg
 */

#ifndef DPSWITCHES_H
#define DPSWITCHES_H

class Network;

class SwitchesDP {

	Network &tree;

	tsl::sparse_map<unsigned long, float> memoENS;
	tsl::sparse_map<unsigned long, float> memoENStilde;
	std::vector<Edge> switches;


	unsigned long hash(unsigned i, unsigned j, unsigned k) ;
	double computeENS(Vertex &i, Vertex &j, unsigned k);
	double computeENSTilde(Vertex &i, Vertex &j, unsigned k);
	void recoverSwitches(Vertex &i, Vertex &j, unsigned k);
	void recoverSwitchesTilde(Vertex &i, Vertex &j, unsigned k);
	void clearSwitches(){switches.clear();};

	unsigned long recursion = 0;
	unsigned long recursionTilde = 0;
	unsigned long uniquedpstate = 0;

	unsigned long numSolved = 0; 			//N - Número de subproblemas de divisão de orçamento efetivamente resolvidos
	unsigned long numExhaustive = 0; 		//E - Número de avaliações que uma busca exaustiva realizaria nesses subproblemas
	unsigned long numPredictor = 0;	  		//P - Número de avaliações realizadas pelo preditor, incluindo a avaliação inicial do incumbente
	unsigned long numCorrective = 0;		//C - Número de avaliações realizadas pela correção
	unsigned long numOptPredictor = 0;		//H - Número de subproblemas em que o preditor já encontrou um valor ótimo

public:
	SwitchesDP(Network &graph);
	virtual ~SwitchesDP();
	void run(unsigned kmax);
	void run(unsigned kmax, unsigned limit_time);

};

#endif /*DPSWITCHES_H*/
